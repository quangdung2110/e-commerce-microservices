#!/usr/bin/env python3
"""Isolated PostgreSQL/Kafka verification tests; --million includes the real million-record benchmark.

Needs Docker, JDK 21 and Maven (PATH, JAVA_HOME or the workspace .tools installations).
No existing Compose/kind services, volumes or topics are used.
"""
import argparse
import json
import os
from pathlib import Path
import secrets
import shutil
import socket
import subprocess
import time
import uuid

ROOT = Path(__file__).resolve().parents[3]


def run(*args, check=True):
    return subprocess.run(args, capture_output=True, text=True, encoding="utf-8", check=check, timeout=180)


def port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--million", action="store_true")
    parser.add_argument("--suite", action="store_true", help="Run the complete Inventory Maven test suite")
    args = parser.parse_args()
    prefix = "outbox-incremental-" + uuid.uuid4().hex[:10]
    names = []
    password = secrets.token_hex(20)
    pg_port, kafka_port = port(), port()
    while kafka_port == pg_port:
        kafka_port = port()
    env = os.environ.copy()
    env["PYTHONUTF8"] = "1"
    java_home = env.get("JAVA_HOME")
    if not java_home:
        installed = sorted((ROOT / ".tools/jdk21").glob("jdk*"))
        if installed:
            java_home = str(installed[-1])
    if java_home:
        env["JAVA_HOME"] = java_home
        env["PATH"] = str(Path(java_home) / "bin") + os.pathsep + env["PATH"]
    maven = shutil.which("mvn") or shutil.which("mvn.cmd")
    if not maven:
        installed = sorted((ROOT / ".tools").glob("apache-maven-*/bin/mvn.cmd"))
        if installed:
            maven = str(installed[-1])
    if not maven or not (java_home or shutil.which("java")):
        raise RuntimeError("Install JDK 21 and Maven, or configure JAVA_HOME/PATH")
    try:
        def start(suffix, image, values, host_port, container_port, memory):
            name = prefix + "-" + suffix
            cmd = ["docker", "run", "-d", "--name", name, "--memory", memory,
                   "-p", f"127.0.0.1:{host_port}:{container_port}"]
            for key, value in values.items():
                cmd += ["-e", f"{key}={value}"]
            names.append(name)
            run(*cmd, image)
            return name

        pg = start("pg", "postgres:16-alpine", {"POSTGRES_PASSWORD": password,
                   "POSTGRES_DB": "inventory_service"}, pg_port, 5432, "768m")
        start("kafka", "confluentinc/cp-kafka:7.5.0", {
            "CLUSTER_ID": "MkU3OEVBNTcwNTJENDM2Qk", "KAFKA_NODE_ID": "1",
            "KAFKA_PROCESS_ROLES": "broker,controller", "KAFKA_CONTROLLER_LISTENER_NAMES": "CONTROLLER",
            "KAFKA_CONTROLLER_QUORUM_VOTERS": "1@localhost:9093",
            "KAFKA_LISTENERS": "PLAINTEXT://0.0.0.0:9094,CONTROLLER://0.0.0.0:9093",
            "KAFKA_ADVERTISED_LISTENERS": f"PLAINTEXT://localhost:{kafka_port}",
            "KAFKA_LISTENER_SECURITY_PROTOCOL_MAP": "PLAINTEXT:PLAINTEXT,CONTROLLER:PLAINTEXT",
            "KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR": "1", "KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR": "1",
            "KAFKA_TRANSACTION_STATE_LOG_MIN_ISR": "1", "KAFKA_HEAP_OPTS": "-Xms256m -Xmx512m"
        }, kafka_port, 9094, "1g")
        for _ in range(90):
            if run("docker", "exec", pg, "pg_isready", check=False).returncode == 0:
                break
            time.sleep(1)
        else:
            raise RuntimeError("PostgreSQL fixture did not start")
        env.update(TEST_DB_URL=f"jdbc:postgresql://localhost:{pg_port}/inventory_service?reWriteBatchedInserts=true",
                   DB_USERNAME="postgres", DB_PASSWORD=password, OUTBOX_TEST_KAFKA=f"localhost:{kafka_port}",
                   INVENTORY_OUTBOX_VERIFIER_ENABLED="false",
                   MANAGEMENT_TRACING_ENABLED="false",
                   OUTBOX_BENCHMARK_MILLION=str(args.million).lower())
        service = ROOT / "java/services/inventory-service"
        selection = [] if args.suite else ["-Dtest=OutboxVerificationIT,OutboxRetentionIT,OutboxVerifierKafkaIT"]
        subprocess.run([maven, "-q", "-f", str(service / "pom.xml"), *selection,
                        "-DargLine=-Xmx512m", "test"], cwd=ROOT, env=env, check=True, timeout=2700)
        report = service / "target/outbox-verification-benchmark.json"
        print(json.dumps(json.loads(report.read_text(encoding="utf-8")), indent=2))
    finally:
        for name in reversed(names):
            run("docker", "rm", "-fv", name, check=False)


if __name__ == "__main__":
    main()
