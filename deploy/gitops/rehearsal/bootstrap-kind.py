#!/usr/bin/env python3
"""Apply the repository's staging rehearsal bootstrap to an isolated kind cluster."""
import argparse
import base64
from pathlib import Path
import re
import runpy
import subprocess
import sys
from urllib.parse import urlsplit

import yaml

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
MESH = ROOT / "deploy/mesh"
sys.path.insert(0, str(MESH))
import local
from kind_preflight import preflight


def runner(config, context):
    def kube(*arguments, capture=False, payload=None):
        result = subprocess.run(["kubectl", "--kubeconfig", str(config), "--context", context, *arguments],
                                input=payload, encoding="utf-8", check=True,
                                stdout=subprocess.PIPE if capture else None)
        return result.stdout if capture else None
    details = yaml.safe_load(kube("config", "view", "--minify", capture=True))
    server = urlsplit(details["clusters"][0]["cluster"]["server"])
    if server.scheme != "https" or server.hostname not in {"127.0.0.1", "localhost", "::1"} or details["contexts"][0]["name"] != context:
        raise RuntimeError("Bootstrap requires an explicitly selected local kind context")
    return kube


def apply(kube, objects):
    kube("apply", "--server-side", "--field-manager=rehearsal-bootstrap", "-f", "-",
         payload=yaml.safe_dump_all(objects, sort_keys=False))


def read_secret(path, namespace, keys=None):
    secret = yaml.safe_load(path.read_text(encoding="utf-8-sig"))
    if (secret["kind"] != "Secret" or secret["metadata"]["namespace"] != namespace
            or (keys and set(secret.get("data", {})) != keys)):
        raise ValueError(f"Invalid staging Secret in {path.name}")
    return secret


def base(kube, args, public, private):
    local.install(config=args.kubeconfig, context=args.context, tools_dir=args.mesh_tools,
                  manifests=args.mesh_manifests)
    subprocess.run([sys.executable, ROOT / "deploy/k8s/data_credentials.py",
                    "--kubeconfig", args.kubeconfig, "--context", args.context], check=True)
    stripe = read_secret(args.stripe_secret, "ecommerce",
                         {"PAYMENT_STRIPE_SECRET_KEY", "PAYMENT_STRIPE_PUBLISHABLE_KEY", "PAYMENT_STRIPE_WEBHOOK_SECRETS"})
    if stripe["metadata"]["name"] != "stripe-sandbox-local":
        raise ValueError("Expected stripe-sandbox-local")
    stripe_key = base64.b64decode(stripe["data"]["PAYMENT_STRIPE_SECRET_KEY"])
    if not stripe_key.startswith((b"sk_test_", b"rk_test_")):
        raise ValueError("Expected a Stripe sandbox key")
    apply(kube, [*private, stripe])

    catalog = yaml.safe_load((ROOT / "deploy/gitops/catalog.json").read_text(encoding="utf-8"))["components"]
    workload_names = (set(catalog) - {"api-gateway"}) | {"traefik"}
    infrastructure = [obj for obj in public
                      if not (obj["kind"] == "Deployment" and obj["metadata"]["name"] in workload_names)
                      and obj["metadata"]["name"] != "kafka-connect-init"]
    jobs = [obj for obj in infrastructure if obj["kind"] == "Job"]
    apply(kube, [obj for obj in infrastructure if obj["kind"] != "Job"])
    for stateful in ("postgres", "postgres-ops", "kafka", "redis", "checkout-redis", "elasticsearch", "minio"):
        kube("-n", "data", "rollout", "status", f"statefulset/{stateful}", "--timeout=12m")
    for job in jobs:
        name = job["metadata"]["name"]
        existing = kube("-n", "data", "get", "job", name, "--ignore-not-found", "-o", "json", capture=True)
        if existing.strip() and any(c["type"] == "Failed" and c["status"] == "True"
                                    for c in yaml.safe_load(existing).get("status", {}).get("conditions", [])):
            kube("-n", "data", "delete", "job", name, "--wait=true")
        apply(kube, [job])
        kube("-n", "data", "wait", "--for=condition=complete", f"job/{name}", "--timeout=6m")
    apply(kube, [{"apiVersion": "v1", "kind": "Namespace", "metadata": {"name": "argocd"}}])
    argo = [obj for obj in yaml.safe_load_all(args.argo_install.read_text(encoding="utf-8")) if obj]
    crds = [obj for obj in argo if obj["kind"] == "CustomResourceDefinition"]
    apply(kube, crds)
    kube("-n", "argocd", "apply", "-f", "-",
         payload=yaml.safe_dump_all([obj for obj in argo if obj["kind"] != "CustomResourceDefinition"], sort_keys=False))
    kube("-n", "argocd", "rollout", "status", "deployment/argocd-server", "--timeout=300s")
    secrets = read_secret(args.gitops_secret, "argocd")
    apply(kube, [secrets])


def release(kube, public):
    kube("apply", "-f", str(HERE / "kind-staging-application.yaml"))
    start_connectors(kube, public)


def start_connectors(kube, public):
    create_connector_job(kube, public)
    wait_connectors(kube)


def create_connector_job(kube, public):
    job, = [obj for obj in public if obj["kind"] == "Job" and obj["metadata"]["name"] == "kafka-connect-init"]
    # Allow Argo and the migrations to initialize the outbox tables on a cold cluster.
    container = job["spec"]["template"]["spec"]["containers"][0]
    next(item for item in container["env"] if item["name"] == "TIMEOUT_SECONDS")["value"] = "1500"
    apply(kube, [job])


def wait_connectors(kube):
    kube("-n", "data", "wait", "--for=condition=complete", "job/kafka-connect-init", "--timeout=27m")
    preflight(lambda *arguments: kube(*arguments, capture=True))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("phase", choices=("base", "release"))
    parser.add_argument("--kubeconfig", type=Path, required=True)
    parser.add_argument("--context", required=True)
    parser.add_argument("--mesh-tools", type=Path, default=local.TOOLS)
    parser.add_argument("--mesh-manifests", type=Path, help="Directory with the four manifests rendered from pinned Istio charts")
    parser.add_argument("--stripe-secret", type=Path)
    parser.add_argument("--argo-install", type=Path)
    parser.add_argument("--gitops-secret", type=Path)
    args = parser.parse_args()
    if not re.fullmatch(r"kind-ecommerce-rehearsal-[a-z0-9-]+", args.context):
        parser.error("Expected an isolated kind-ecommerce-rehearsal-* context")
    if args.phase == "base" and not all((args.stripe_secret, args.argo_install, args.gitops_secret)):
        parser.error("base requires --stripe-secret, --argo-install and --gitops-secret")
    kube = runner(args.kubeconfig, args.context)
    public, private = runpy.run_path(str(HERE / "render-stack.py"))["render"]()
    if args.phase == "base":
        base(kube, args, public, private)
    else:
        release(kube, public)


if __name__ == "__main__":
    main()
