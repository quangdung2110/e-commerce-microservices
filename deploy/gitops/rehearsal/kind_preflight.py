#!/usr/bin/env python3
"""Check that the rehearsal's gateway probes and CDC sources agree with the stack."""
import argparse
import json
import re
import subprocess
from urllib.parse import urlsplit

import yaml

CONNECTOR_FILES = {
    "inventory-service": "inventory-outbox.json",
    "order-service": "order-outbox.json",
    "payment-service": "payment-outbox.json",
    "product-service": "product-outbox.json",
    "promotion-service": "promotion-outbox.json",
    "review-service": "review-outbox.json",
}


def index(docs):
    return {(obj["kind"], obj["metadata"].get("namespace"), obj["metadata"]["name"]): obj
            for obj in docs if obj}


def connector_target(config):
    host = config["database.hostname"].removesuffix(".data.svc.cluster.local")
    return host, int(config.get("database.port", "5432")), config["database.dbname"]


def connector_sources(docs):
    objects = index(docs)
    job = objects["Job", "data", "kafka-connect-init"]
    volumes = job["spec"]["template"]["spec"]["volumes"]
    config_name = next(volume["configMap"]["name"] for volume in volumes if volume["name"] == "connectors")
    files = objects["ConfigMap", "data", config_name]["data"]
    sources = {}
    for workload, filename in CONNECTOR_FILES.items():
        spec = objects["Deployment", "ecommerce", workload]["spec"]["template"]["spec"]
        env = {item["name"]: item.get("value") for item in spec["containers"][0]["env"]}
        jdbc = env.get("PAYMENT_DATABASE_URL") if workload == "payment-service" else env.get("DB_URL")
        if not jdbc or not jdbc.startswith("jdbc:postgresql://"):
            raise ValueError(f"Missing explicit PostgreSQL JDBC target for {workload}")
        url = urlsplit(jdbc.removeprefix("jdbc:"))
        expected = (url.hostname.removesuffix(".data.svc.cluster.local"), url.port or 5432, url.path.lstrip("/"))
        config = json.loads(re.sub(r"\$\{[A-Z_][A-Z0-9_]*:([^}]*)\}", r"\1", files[filename]))
        if connector_target(config["config"]) != expected:
            raise ValueError(f"{config['name']} and {workload} use different PostgreSQL sources")
        if config["name"] in sources:
            raise ValueError("Duplicate connector name in bootstrap")
        sources[config["name"]] = expected
    return sources


def validate_health_checks(docs, topology):
    objects = index(docs)
    spec = objects["Deployment", "edge", "traefik"]["spec"]["template"]["spec"]
    config_name = next(volume["configMap"]["name"] for volume in spec["volumes"]
                       if volume["name"] == "etc-traefik-dynamic")
    routes = yaml.safe_load(objects["ConfigMap", "edge", config_name]["data"]["routes.yml"])
    for name, service in routes["http"]["services"].items():
        health = service.get("loadBalancer", {}).get("healthCheck")
        allowed = {rule["path"] for rule in topology["health_checks"].get(name, [])
                   if "edge/traefik" in rule["callers"]}
        if health and health["path"] not in allowed:
            raise ValueError(f"Traefik health check for {name} is not allowed by Istio")


def preflight(kube):
    def get(namespace, *args):
        return json.loads(kube("-n", namespace, "get", *args, "-o", "json"))

    job = get("data", "job", "kafka-connect-init")
    config_name = next(volume["configMap"]["name"] for volume in job["spec"]["template"]["spec"]["volumes"]
                       if volume["name"] == "connectors")
    config = get("data", "configmap", config_name)
    workloads = get("ecommerce", "deploy", *CONNECTOR_FILES)["items"]
    expected = connector_sources([job, config, *workloads])
    for name, target in expected.items():
        def connect(resource):
            return json.loads(kube("-n", "data", "exec", "deployment/kafka-connect", "-c", "kafka-connect",
                                   "--", "curl", "-fsS", "--max-time", "15",
                                   f"http://127.0.0.1:8083/connectors/{name}/{resource}"))

        if connector_target(connect("config")) != target:
            raise ValueError(f"Live connector {name} points to a different PostgreSQL source than its workload")
        status = connect("status")
        tasks = status.get("tasks", [])
        if status["connector"]["state"] != "RUNNING" or not tasks or any(task["state"] != "RUNNING" for task in tasks):
            raise ValueError(f"Connector {name} and all its tasks must be RUNNING")
        print(f"{name}: RUNNING on {target[0]}:{target[1]}/{target[2]}", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--kubeconfig", required=True)
    parser.add_argument("--context", required=True)
    args = parser.parse_args()
    if not args.context.startswith("kind-ecommerce-rehearsal-"):
        parser.error("Use an isolated kind-ecommerce-rehearsal-* context")
    cmd = ["kubectl", "--kubeconfig", args.kubeconfig, "--context", args.context]

    def kube(*arguments):
        result = subprocess.run([*cmd, *arguments], capture_output=True, encoding="utf-8", check=False)
        if result.returncode:
            raise RuntimeError(f"Rehearsal preflight failed to read {arguments[2]} in namespace {arguments[1]}")
        return result.stdout

    preflight(kube)


if __name__ == "__main__":
    main()
