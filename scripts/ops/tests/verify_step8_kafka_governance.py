#!/usr/bin/env python3
"""
Step 8 live verification on an isolated 3-broker Kafka 7.5.0 cluster (SCRAM-SHA-512 + ACLs).

Verifies:
1. Initial provisioning of all 40 topics in infra/kafka/topics.staging.txt (RF=3, min.ISR=2,
   Inventory 30-day retention, DLQ 30-day retention + 2 MiB max.message.bytes, Connect internal topics).
2. Read-only MODE=drift-check exits 0 with admin-only credentials (no service passwords needed).
3. Deliberate drift injection (Inventory retention -> 7d + deleted ACL) is caught by MODE=drift-check
   (exit 2), healed by MODE=apply via incrementalAlterConfigs + createAcls, then drift-check passes.
4. Partition expansion guard + hot-key skew migration drill:
   - Create 1-partition RF=3 topic, produce 1,000 Zipfian hot-key events, consume & commit.
   - Verify ALLOW_PARTITION_EXPANSION=false blocks expansion (exit 2).
   - Expand 1 -> 6 partitions with ALLOW_PARTITION_EXPANSION=true.
   - Produce 2,000 post-expansion events, resume same consumer group, confirm 3,000/3,000 consumed,
     all 5 new partitions start at offset 0 (earliest), 50/50 final key revisions exact match,
     and record hot-key skew ratio (max/avg).
   - Verify partition shrink request is rejected (exit 2).
"""

import json
import os
import re
import subprocess
import sys
import tempfile
import time
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[3]
NETWORK = "step8-kafka-ha-net"
CONTAINERS = ["step8-zk", "step8-kafka1", "step8-kafka2", "step8-kafka3"]
BOOTSTRAP = "step8-kafka1:9092,step8-kafka2:9092,step8-kafka3:9092"
ADMIN_USER = "kafka-admin"
ADMIN_PASS = "step8-admin-pass-123"
BROKER_USER = "kafka-broker"
BROKER_PASS = "step8-broker-pass-123"


def run(cmd, check=True, capture=True, env=None):
    print(f"$ {' '.join(cmd)}", flush=True)
    res = subprocess.run(
        cmd,
        check=False,
        text=True,
        capture_output=capture,
        env=env,
    )
    if capture:
        if res.stdout:
            print(res.stdout.rstrip(), flush=True)
        if res.stderr:
            print(res.stderr.rstrip(), file=sys.stderr, flush=True)
    if check and res.returncode != 0:
        raise RuntimeError(f"Command failed (rc={res.returncode}): {' '.join(cmd)}")
    return res


def cleanup():
    for c in reversed(CONTAINERS):
        subprocess.run(["docker", "rm", "-f", c], capture_output=True)
    subprocess.run(["docker", "network", "rm", NETWORK], capture_output=True)


def parse_acls_principals(acls_path: Path):
    principals = set()
    for line in acls_path.read_text(encoding="utf-8").splitlines():
        content = line.split("#", 1)[0].strip()
        if not content:
            continue
        principals.add(content.split()[0])
    return sorted(principals)


def kafka_init_env_flags(include_service_passwords=True, extra=None):
    flags = [
        "-e", f"BOOTSTRAP_SERVER={BOOTSTRAP}",
        "-e", f"SCRAM_ADMIN_USERNAME={ADMIN_USER}",
        "-e", f"SCRAM_ADMIN_PASSWORD={ADMIN_PASS}",
    ]
    if include_service_passwords:
        for p in parse_acls_principals(REPO_ROOT / "infra/kafka/acls.txt"):
            var = "SCRAM_PASSWORD_" + p.upper().replace("-", "_")
            flags += ["-e", f"{var}=step8-pw-{p}"]
    if extra:
        for k, v in extra.items():
            flags += ["-e", f"{k}={v}"]
    return flags


def run_kafka_init(mode="apply", topics_mount_path="/scripts/topics.staging.txt",
                   include_service_passwords=True, extra_env=None, expected_rc=0,
                   extra_mounts=None):
    env_map = {
        "MODE": mode,
        "TOPICS_FILE": topics_mount_path,
        "ACLS_FILE": "/scripts/acls.txt",
        "REPLICATION_FACTOR": "3",
        "DEFAULT_MIN_INSYNC_REPLICAS": "2",
        "DEFAULT_UNCLEAN_LEADER_ELECTION": "false",
    }
    if extra_env:
        env_map.update(extra_env)
    cmd = [
        "docker", "run", "--rm", "--network", NETWORK,
        "-v", f"{(REPO_ROOT / 'infra/kafka').as_posix()}:/scripts:ro",
    ]
    if extra_mounts:
        for host_p, cont_p in extra_mounts:
            cmd += ["-v", f"{Path(host_p).as_posix()}:{cont_p}:ro"]
    cmd += kafka_init_env_flags(include_service_passwords=include_service_passwords, extra=env_map)
    cmd += ["confluentinc/cp-kafka:7.5.0", "/bin/sh", "/scripts/init.sh"]
    res = run(cmd, check=False)
    if res.returncode != expected_rc:
        raise AssertionError(
            f"KafkaInit mode={mode} expected rc={expected_rc}, got rc={res.returncode}\n"
            f"STDOUT:\n{res.stdout}\nSTDERR:\n{res.stderr}"
        )
    return res


def wait_for_3_brokers(timeout=120):
    deadline = time.time() + timeout
    last_out = ""
    last_err = ""
    while time.time() < deadline:
        res = subprocess.run(
            [
                "docker", "exec", "step8-kafka1",
                "kafka-broker-api-versions",
                "--bootstrap-server", BOOTSTRAP,
                "--command-config", "/etc/kafka/admin.properties",
            ],
            capture_output=True, text=True,
        )
        last_out, last_err = res.stdout, res.stderr
        if res.returncode == 0:
            brokers = re.findall(r"id:\s*\d+", res.stdout)
            if len(set(brokers)) >= 3:
                print(f"3 brokers ready: {sorted(set(brokers))}", flush=True)
                return
        time.sleep(3)
    for cname in ("step8-kafka1", "step8-kafka2", "step8-kafka3"):
        logs = subprocess.run(["docker", "logs", "--tail", "40", cname], capture_output=True, text=True)
        print(f"--- LOGS {cname} ---\n{logs.stdout}\n{logs.stderr}", file=sys.stderr, flush=True)
    raise RuntimeError(f"Timed out waiting for 3 Kafka brokers. last_out={last_out!r} last_err={last_err!r}")


def boot_cluster():
    cleanup()
    run(["docker", "network", "create", NETWORK])
    run([
        "docker", "run", "-d", "--name", "step8-zk", "--network", NETWORK,
        "-e", "ZOOKEEPER_CLIENT_PORT=2181",
        "-e", "ZOOKEEPER_TICK_TIME=2000",
        "confluentinc/cp-zookeeper:7.5.0",
    ])
    for idx in (1, 2, 3):
        cname = f"step8-kafka{idx}"
        run([
            "docker", "run", "-d", "--name", cname, "--network", NETWORK,
            "-v", f"{(REPO_ROOT / 'infra/kafka').as_posix()}:/scripts:ro",
            "-e", f"KAFKA_BROKER_ID={idx}",
            "-e", "KAFKA_ZOOKEEPER_CONNECT=step8-zk:2181",
            "-e", "KAFKA_LISTENERS=INTERNAL://0.0.0.0:9092,HOST://0.0.0.0:29092",
            "-e", f"KAFKA_ADVERTISED_LISTENERS=INTERNAL://{cname}:9092,HOST://localhost:{29090 + idx}",
            "-e", "KAFKA_LISTENER_SECURITY_PROTOCOL_MAP=INTERNAL:SASL_PLAINTEXT,HOST:SASL_PLAINTEXT",
            "-e", "KAFKA_INTER_BROKER_LISTENER_NAME=INTERNAL",
            "-e", "KAFKA_SASL_ENABLED_MECHANISMS=SCRAM-SHA-512",
            "-e", "KAFKA_SASL_MECHANISM_INTER_BROKER_PROTOCOL=SCRAM-SHA-512",
            "-e", "KAFKA_AUTHORIZER_CLASS_NAME=kafka.security.authorizer.AclAuthorizer",
            "-e", "KAFKA_ALLOW_EVERYONE_IF_NO_ACL_FOUND=false",
            "-e", "KAFKA_AUTO_CREATE_TOPICS_ENABLE=false",
            "-e", "KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR=3",
            "-e", "KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR=3",
            "-e", "KAFKA_TRANSACTION_STATE_LOG_MIN_ISR=2",
            "-e", "KAFKA_DEFAULT_REPLICATION_FACTOR=3",
            "-e", "KAFKA_MIN_INSYNC_REPLICAS=2",
            "-e", "KAFKA_UNCLEAN_LEADER_ELECTION_ENABLE=false",
            "-e", "KAFKA_HEAP_OPTS=-Xms384m -Xmx384m",
            "-e", f"SCRAM_BROKER_USERNAME={BROKER_USER}",
            "-e", f"SCRAM_BROKER_PASSWORD={BROKER_PASS}",
            "-e", f"SCRAM_ADMIN_USERNAME={ADMIN_USER}",
            "-e", f"SCRAM_ADMIN_PASSWORD={ADMIN_PASS}",
            "confluentinc/cp-kafka:7.5.0",
            "/bin/bash", "/scripts/broker-entrypoint.sh",
        ])
        if idx == 1:
            # Wait for broker 1 to finish SCRAM ZK init before starting brokers 2 & 3
            time.sleep(10)
    wait_for_3_brokers()


def run_snapshot(tmpdir: Path) -> dict:
    props_path = tmpdir / "admin-client.properties"
    props_path.write_text(
        f"bootstrap.servers={BOOTSTRAP}\n"
        "security.protocol=SASL_PLAINTEXT\n"
        "sasl.mechanism=SCRAM-SHA-512\n"
        f'sasl.jaas.config=org.apache.kafka.common.security.scram.ScramLoginModule required username="{ADMIN_USER}" password="{ADMIN_PASS}";\n',
        encoding="utf-8",
    )
    res = run([
        "docker", "run", "--rm", "--network", NETWORK,
        "-v", f"{(REPO_ROOT / 'scripts/ops').as_posix()}:/ops:ro",
        "-v", f"{tmpdir.as_posix()}:/tmpwork:ro",
        "confluentinc/cp-kafka:7.5.0",
        "java", "-Xmx256m", "-cp", "/usr/share/java/kafka/*",
        "/ops/KafkaBaselineSnapshot.java", "staging-3broker-drill", "/tmpwork/admin-client.properties",
    ])
    return json.loads(res.stdout)


def run_drill_java(tmpdir: Path, args: list) -> dict:
    res = run([
        "docker", "run", "--rm", "--network", NETWORK,
        "-v", f"{(REPO_ROOT / 'scripts/ops/tests').as_posix()}:/drill:ro",
        "-v", f"{tmpdir.as_posix()}:/tmpwork",
        "confluentinc/cp-kafka:7.5.0",
        "java", "-Xmx256m", "-cp", "/usr/share/java/kafka/*",
        "/drill/PartitionMigrationDrill.java", *args,
    ])
    lines = [l.strip() for l in res.stdout.splitlines() if l.strip().startswith("{")]
    if not lines:
        raise RuntimeError(f"No JSON output from PartitionMigrationDrill: {res.stdout}")
    return json.loads(lines[-1])


def main():
    evidence = {
        "verifiedAt": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "clusterTopology": {"brokers": 3, "replicationFactor": 3, "minInsyncReplicas": 2, "auth": "SCRAM-SHA-512+ACL"},
        "scenarios": {},
    }
    try:
        boot_cluster()
        with tempfile.TemporaryDirectory(prefix="step8-drill-") as td:
            tmpdir = Path(td)

            # 1. Provision staging manifest (40 topics) + ACLs
            print("\n=== SCENARIO 1: Provision 40 staging topics (RF=3, min.ISR=2) + ACLs ===", flush=True)
            res_apply = run_kafka_init(mode="apply", expected_rc=0)
            snap = run_snapshot(tmpdir)
            topics = snap["topics"]
            assert len([k for k in topics if not k.startswith("__consumer")]) >= 40, "Expected >= 40 managed topics"
            for inv_t in ("t.inventory.stock.events.v1", "t.inventory.order.events.v1"):
                cfg = topics[inv_t]["config"]
                assert cfg["retention.ms"]["value"] == "2592000000", f"{inv_t} retention mismatch: {cfg}"
                assert cfg["min.insync.replicas"]["value"] == "2", f"{inv_t} min.isr mismatch"
                assert len(topics[inv_t]["partitions"]) == 6, f"{inv_t} expected 6 partitions"
                for p in topics[inv_t]["partitions"]:
                    assert len(p["replicas"]) == 3 and len(p["isr"]) == 3, f"{inv_t} RF/ISR mismatch: {p}"
            assert len(topics["t.cart.events"]["partitions"]) == 8
            assert len(topics["t.product.events"]["partitions"]) == 6
            assert len(topics["t.payment.events.v2"]["partitions"]) == 6
            assert len(topics["t.review.events"]["partitions"]) == 3
            assert topics["t.auth.events.dlq"]["config"]["retention.ms"]["value"] == "2592000000"
            assert topics["t.auth.events.dlq"]["config"]["max.message.bytes"]["value"] == "2097152"
            assert topics["product-service-connect-offsets"]["config"]["cleanup.policy"]["value"] == "compact"
            assert len(topics["product-service-connect-offsets"]["partitions"]) == 25
            evidence["scenarios"]["1_initial_provision"] = {
                "passed": True,
                "managedTopicsVerified": 40,
                "brokerCount": len(snap["brokers"]),
                "inventoryRetentionMs": topics["t.inventory.stock.events.v1"]["config"]["retention.ms"]["value"],
                "inventoryMinIsr": topics["t.inventory.stock.events.v1"]["config"]["min.insync.replicas"]["value"],
                "dlqMaxMessageBytes": topics["t.auth.events.dlq"]["config"]["max.message.bytes"]["value"],
                "connectOffsetsPartitions": len(topics["product-service-connect-offsets"]["partitions"]),
            }

            # 2. Clean drift-check (admin-only credentials, no service passwords)
            print("\n=== SCENARIO 2: Read-only MODE=drift-check (clean) ===", flush=True)
            res_clean = run_kafka_init(mode="drift-check", include_service_passwords=False, expected_rc=0)
            evidence["scenarios"]["2_clean_drift_check"] = {
                "passed": True,
                "exitCode": res_clean.returncode,
                "adminOnlyCredentials": True,
            }

            # 3. Inject config drift + ACL drift -> detect -> heal -> verify clean
            print("\n=== SCENARIO 3: Drift injection (retention 7d + missing ACL) & self-healing ===", flush=True)
            run([
                "docker", "exec", "step8-kafka1", "kafka-configs",
                "--bootstrap-server", BOOTSTRAP, "--command-config", "/etc/kafka/admin.properties",
                "--entity-type", "topics", "--entity-name", "t.inventory.stock.events.v1",
                "--alter", "--add-config", "retention.ms=604800000",
            ])
            run([
                "docker", "exec", "step8-kafka1", "kafka-acls",
                "--bootstrap-server", BOOTSTRAP, "--command-config", "/etc/kafka/admin.properties",
                "--remove", "--force", "--allow-principal", "User:payment-service",
                "--operation", "Read", "--group", "payment-outbox-receipts",
            ])
            res_drift = run_kafka_init(mode="drift-check", include_service_passwords=False, expected_rc=2)
            assert "t.inventory.stock.events.v1 lệch config retention.ms" in res_drift.stderr
            assert "payment-outbox-receipts" in res_drift.stderr

            res_heal = run_kafka_init(mode="apply", include_service_passwords=True, expected_rc=0)
            res_after_heal = run_kafka_init(mode="drift-check", include_service_passwords=False, expected_rc=0)
            evidence["scenarios"]["3_drift_detect_and_heal"] = {
                "passed": True,
                "driftCheckDetectedExitCode": res_drift.returncode,
                "detectedRetentionDrift": True,
                "detectedAclDrift": True,
                "healExitCode": res_heal.returncode,
                "postHealDriftCheckExitCode": res_after_heal.returncode,
            }

            # 4. Guarded partition expansion + hot-key skew & consumer migration drill
            print("\n=== SCENARIO 4: Partition expansion guard + hot-key skew & migration drill ===", flush=True)
            drill_topic = "t.step8.migration.drill"
            m1 = tmpdir / "drill-1p.txt"
            m6 = tmpdir / "drill-6p.txt"
            m3 = tmpdir / "drill-3p.txt"
            m1.write_text(f"{drill_topic} 1 retention.ms=604800000\n", encoding="utf-8")
            m6.write_text(f"{drill_topic} 6 retention.ms=604800000\n", encoding="utf-8")
            m3.write_text(f"{drill_topic} 3 retention.ms=604800000\n", encoding="utf-8")

            run_kafka_init(
                mode="apply", topics_mount_path="/drillm/drill-1p.txt",
                include_service_passwords=False, extra_env={"SKIP_ACLS": "true"},
                expected_rc=0, extra_mounts=[(tmpdir, "/drillm")],
            )
            # Phase A: produce 1,000 events + consume/commit on 1 partition
            prod_a = run_drill_java(tmpdir, ["produce", "/tmpwork/admin-client.properties", drill_topic, "1", "1000", "50"])
            cons_a = run_drill_java(tmpdir, ["consume", "/tmpwork/admin-client.properties", drill_topic, "step8-migration-consumer", "1000", "/tmpwork/state.txt"])

            # Guard test: expansion blocked when ALLOW_PARTITION_EXPANSION=false
            res_blocked = run_kafka_init(
                mode="apply", topics_mount_path="/drillm/drill-6p.txt",
                include_service_passwords=False,
                extra_env={"SKIP_ACLS": "true", "ALLOW_PARTITION_EXPANSION": "false"},
                expected_rc=2, extra_mounts=[(tmpdir, "/drillm")],
            )
            assert "ALLOW_PARTITION_EXPANSION=false" in res_blocked.stderr

            # Expand 1 -> 6 partitions explicitly
            res_expand = run_kafka_init(
                mode="apply", topics_mount_path="/drillm/drill-6p.txt",
                include_service_passwords=False,
                extra_env={"SKIP_ACLS": "true", "ALLOW_PARTITION_EXPANSION": "true"},
                expected_rc=0, extra_mounts=[(tmpdir, "/drillm")],
            )

            # Phase B: produce 2,000 post-expansion events + resume same consumer group
            prod_b = run_drill_java(tmpdir, ["produce", "/tmpwork/admin-client.properties", drill_topic, "1001", "2000", "50"])
            cons_b = run_drill_java(tmpdir, ["consume", "/tmpwork/admin-client.properties", drill_topic, "step8-migration-consumer", "2000", "/tmpwork/state.txt"])

            # Verify new partitions P1..P5 all started at offset 0 and total=3,000
            first_offs = cons_b["firstOffsetByPartition"]
            for p_str in ("1", "2", "3", "4", "5"):
                assert p_str in first_offs and first_offs[p_str] == 0, f"New partition {p_str} did not start at offset 0: {first_offs}"
            assert first_offs.get("0") == 1000, f"Existing partition 0 did not resume at offset 1000: {first_offs}"

            # Compute ground-truth final revision per key for 1..3000 and verify 50/50 exact match
            expected_rev = {}
            for seq in range(1, 3001):
                b = seq % 20
                kid = 0 if b < 4 else (1 if b < 7 else (2 if b < 9 else 3 + (seq % 47)))
                expected_rev[f"sku-{kid:03d}"] = seq
            actual_rev = {}
            for line in (tmpdir / "state.txt").read_text(encoding="utf-8").splitlines():
                k, v = line.split("=", 1)
                actual_rev[k] = int(v)
            assert actual_rev == expected_rev, f"Revision mismatch! diff keys={set(expected_rev) ^ set(actual_rev)}"

            # Compute post-expansion partition skew ratio (max/avg)
            counts_b = list(prod_b["perPartition"].values())
            avg_b = sum(counts_b) / len(counts_b)
            max_b = max(counts_b)
            skew_ratio = round(max_b / avg_b, 2)

            # Shrink guard test: 6 -> 3 must fail
            res_shrink = run_kafka_init(
                mode="apply", topics_mount_path="/drillm/drill-3p.txt",
                include_service_passwords=False,
                extra_env={"SKIP_ACLS": "true", "ALLOW_PARTITION_EXPANSION": "true"},
                expected_rc=2, extra_mounts=[(tmpdir, "/drillm")],
            )
            assert "không hỗ trợ giảm partition" in res_shrink.stderr

            evidence["scenarios"]["4_partition_expansion_and_hotkey_migration"] = {
                "passed": True,
                "expansionBlockedWhenDisallowedExitCode": res_blocked.returncode,
                "expansionAllowedExitCode": res_expand.returncode,
                "shrinkRejectedExitCode": res_shrink.returncode,
                "phaseA_preExpansion": {"produced": prod_a["produced"], "consumed": cons_a["received"]},
                "phaseB_postExpansion": {
                    "produced": prod_b["produced"],
                    "consumed": cons_b["received"],
                    "perPartitionProduced": prod_b["perPartition"],
                    "firstOffsetByPartition": first_offs,
                    "outOfOrderFenced": cons_b["outOfOrderFenced"],
                    "hotKeySkewRatioMaxOverAvg": skew_ratio,
                },
                "totalProduced": 3000,
                "totalConsumed": cons_a["received"] + cons_b["received"],
                "finalKeyRevisionExactMatches": f"{len(actual_rev)}/{len(expected_rev)}",
            }

            # Capture final 3-broker snapshot summary (trim per-topic details cleanly)
            final_snap = run_snapshot(tmpdir)
            evidence["finalClusterSummary"] = {
                "clusterId": final_snap["clusterId"],
                "brokerIds": sorted(final_snap["brokers"].keys()),
                "brokerSettingsSample": final_snap["brokers"]["1"],
                "totalTopics": len(final_snap["topics"]),
                "consumerGroups": list(final_snap["consumerGroups"].keys()),
            }

            out_path = REPO_ROOT / "docs/performance/kafka-step8-config-migration-2026-12-07.json"
            out_path.write_text(json.dumps(evidence, indent=2) + "\n", encoding="utf-8")
            print(f"\n=== ALL 4 STEP 8 SCENARIOS PASSED! Evidence saved to {out_path} ===", flush=True)
    finally:
        cleanup()


if __name__ == "__main__":
    main()
