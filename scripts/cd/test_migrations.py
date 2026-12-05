#!/usr/bin/env python3
"""Exercise every up migration twice in an isolated, disposable Docker PostgreSQL instance."""
import argparse
import json
import os
from pathlib import Path
import secrets
import subprocess
import time
import uuid

from migration_compatibility import verify_compatibility

ROOT = Path(__file__).resolve().parents[2]
POSTGRES = "postgres:16-alpine@sha256:cf78e76683b9ca8c5733cbbdce6c9262b45b6767934dd0a95e671f9a0fc20685"


def docker(*args, env=None, input_text=None, check=True):
    result = subprocess.run(["docker", *args], env=env, input=input_text, text=True, encoding="utf-8", capture_output=True)
    if check and result.returncode:
        # DB URL/password can appear in client errors. Keep detailed diagnostics local.
        raise RuntimeError("Docker migration check failed: " + (result.stderr.splitlines()[-1][:200] if "run" not in args else "runner exited unsuccessfully (output redacted)"))
    return result


def verify(image, output=None, previous_image=None, compatibility_only=False):
    components = json.loads((ROOT / "deploy/gitops/catalog.json").read_text(encoding="utf-8"))["components"]
    engines = {name: component["migration"] for name, component in components.items() if component.get("migration")}
    prefix = "cd-migrations-" + uuid.uuid4().hex[:10]
    database = prefix + "-pg"
    password = secrets.token_hex(24)
    env = {**os.environ, "POSTGRES_PASSWORD": password}
    network_created = pg_created = False
    reports = []
    try:
        docker("network", "create", "--internal", prefix)
        network_created = True
        docker("run", "-d", "--name", database, "--network", prefix, "--network-alias", "database", "-e", "POSTGRES_PASSWORD", POSTGRES, env=env)
        pg_created = True
        for _ in range(60):
            if docker("exec", database, "pg_isready", "-h", "127.0.0.1", "-U", "postgres", check=False).returncode == 0:
                break
            time.sleep(1)
        else:
            raise RuntimeError("Disposable PostgreSQL did not become ready")
        for name, engine in (() if compatibility_only else engines.items()):
            db = name.replace("-", "_")
            role = db + "_owner"
            sql = f"CREATE ROLE {role} LOGIN PASSWORD '{password}';\nCREATE DATABASE {db} OWNER {role};\n"
            docker("exec", "-i", database, "psql", "-v", "ON_ERROR_STOP=1", "-U", "postgres", input_text=sql)
            migration_env = {**os.environ, "MIGRATION_SERVICE": name, "FLYWAY_URL": f"jdbc:postgresql://database:5432/{db}?sslmode=disable",
                             "FLYWAY_USER": role, "FLYWAY_PASSWORD": password,
                             "MIGRATE_DATABASE_URL": f"postgres://{role}:{password}@database:5432/{db}?sslmode=disable"}
            flags = [item for key in ("MIGRATION_SERVICE", "FLYWAY_URL", "FLYWAY_USER", "FLYWAY_PASSWORD", "MIGRATE_DATABASE_URL") for item in ("-e", key)]
            runner = prefix + "-runner"
            runners = ([previous_image] if previous_image else []) + [image, image]
            for runner_image in runners:
                try:
                    docker("run", "--rm", "--name", runner, "--network", prefix, "--memory", "512m", "--cpus", "1", "--read-only", "--tmpfs", "/tmp:rw,size=256m,mode=1777", "--cap-drop", "ALL", "--security-opt", "no-new-privileges", *flags, runner_image, env=migration_env)
                finally:
                    docker("rm", "-f", runner, check=False)
            table = "flyway_schema_history" if engine == "flyway" else "schema_migrations"
            count = docker("exec", database, "psql", "-U", "postgres", "-d", db, "-Atc", "SELECT count(*) FROM public." + table).stdout.strip()
            if not count.isdigit() or int(count) < 1:
                raise RuntimeError("Migration history was not recorded for " + name)
            reports.append({"service": name, "engine": engine, "first_run": "passed", "repeat_run": "passed", "history_rows": int(count),
                            "previous_engine_upgrade": "passed" if previous_image else "not-requested"})
            print(name + ": initial and repeat migration passed", flush=True)
        compatibility, upgrades = verify_compatibility(docker, database, prefix, image, password, engines)
    finally:
        if pg_created:
            docker("rm", "-fv", database, check=False)
        if network_created:
            docker("network", "rm", prefix, check=False)
    if output:
        Path(output).parent.mkdir(parents=True, exist_ok=True)
        report = {"postgres_image": POSTGRES, "results": reports, "compatibility": compatibility,
                  "upgrade_coverage": upgrades}
        Path(output).write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    return reports


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--image", required=True)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--previous-image", help="Optional old runner: first populate its history, then upgrade and repeat with the new runner")
    parser.add_argument("--compatibility-only", action="store_true", help="Run upgrade fixtures without the clean-install loops")
    args = parser.parse_args()
    verify(args.image, args.output, args.previous_image, args.compatibility_only)
