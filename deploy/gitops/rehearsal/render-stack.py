"""Render the local Kubernetes stack for Argo CD and separate bootstrap Secrets."""

import subprocess
import sys
from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "deploy/mesh"))
from local import prepare_layer
from kind_preflight import connector_sources, validate_health_checks

PROJECT = "ecommerce-staging-local"
HERE = Path(__file__).resolve().parent
PRIVATE = ROOT / ".tools/gitops-local"
MESH = ROOT / "deploy/mesh"


def key(doc):
    return doc["kind"], doc["metadata"].get("namespace"), doc["metadata"]["name"]


def render():
    topology = yaml.safe_load((MESH / "topology.yaml").read_text(encoding="utf-8"))
    platform = {key(doc) for path in (MESH / "generated").glob("*.yaml")
                for doc in yaml.safe_load_all(path.read_text(encoding="utf-8")) if doc}
    public, private = [], []
    for layer in ("infra", "services", "observability"):
        raw = subprocess.check_output(
            ["kubectl", "kustomize", "--load-restrictor", "LoadRestrictionsNone", str(ROOT / "deploy/k8s" / layer)],
            encoding="utf-8",
        )
        docs = prepare_layer(layer, [doc for doc in yaml.safe_load_all(raw) if doc], topology, PROJECT)
        for doc in docs:
            kind, namespace, name = key(doc)
            if key(doc) in platform:
                continue
            if kind == "Service" and doc["spec"].get("type") == "LoadBalancer":
                doc["spec"]["type"] = "ClusterIP"
                doc["spec"].pop("externalTrafficPolicy", None)
            if kind == "Job":
                # Keep completed jobs so Argo CD self-heal does not recreate them after TTL.
                doc["spec"].pop("ttlSecondsAfterFinished", None)
            if (kind, namespace, name) == ("StatefulSet", "data", "elasticsearch"):
                # A cold index bootstrap uses native memory beyond the configured JVM heap.
                container = doc["spec"]["template"]["spec"]["containers"][0]
                container["resources"]["limits"]["memory"] = "1536Mi"
            if (kind, namespace, name) == ("Deployment", "data", "kafka-connect"):
                worker = doc["spec"]["template"]["spec"]["containers"][0]
                worker["startupProbe"] = {"exec": worker["readinessProbe"]["exec"],
                                          "timeoutSeconds": 5, "periodSeconds": 10, "failureThreshold": 72}
            if (kind, namespace, name) == ("Deployment", "ecommerce", "checkout-service"):
                # A cold start on one kind node shares CPU with all upstreams.
                env = doc["spec"]["template"]["spec"]["containers"][0]["env"]
                env.append({"name": "CHECKOUT_CLIENT_WARMUP_TIMEOUT", "value": "120s"})
            if (kind, namespace, name) == ("Deployment", "ecommerce", "payment-service"):
                stripe = {"PAYMENT_STRIPE_SECRET_KEY", "PAYMENT_STRIPE_PUBLISHABLE_KEY", "PAYMENT_STRIPE_WEBHOOK_SECRETS"}
                env = doc["spec"]["template"]["spec"]["containers"][0]["env"]
                # Leave room for native memory during startup within the kind container limit.
                env.append({"name": "JAVA_OPTS",
                            "value": "-Xms128m -Xmx512m -XX:+UseG1GC -XX:+ExitOnOutOfMemoryError"})
                for entry in env:
                    if entry["name"] in stripe:
                        entry.pop("value", None)
                        entry["valueFrom"] = {"secretKeyRef": {"name": "stripe-sandbox-local", "key": entry["name"]}}
            if kind == "Secret":
                private.append(doc)
            else:
                public.append(doc)
    connector_sources(public)
    validate_health_checks(public, topology)
    return public, private


def main():
    public, private = render()
    (HERE / "stack").mkdir(exist_ok=True)
    PRIVATE.mkdir(parents=True, exist_ok=True)
    (HERE / "stack/resources.yaml").write_text(yaml.safe_dump_all(public, sort_keys=False), encoding="utf-8")
    (PRIVATE / "stack-secrets.yaml").write_text(yaml.safe_dump_all(private, sort_keys=False), encoding="utf-8")
    print(f"Rendered {len(public)} resources and separated {len(private)} local Secret manifests")


if __name__ == "__main__":
    main()
