"""Bootstrap and verify the persistent, private kind staging cluster."""
import argparse
from pathlib import Path
import runpy
import sys

import yaml

from common import ROOT, SHA, catalog, read_json, write_json
from kind_staging_release import SSH_URL
from service_staging_pilot import (
    REHEARSAL, WORKLOADS, database_for, fit_rehearsal_node, key, resource, secret,
    service_apps, snapshot, verify, wait_sync, workload_secrets,
)

CONTEXT = "kind-ecommerce-rehearsal-official-staging"
PROJECT = "ecommerce-kind-service-staging"


def inventory(public):
    pods = {key(obj): obj["spec"]["template"]["spec"] for obj in public if obj["kind"] == "Deployment"}
    roles = {(database, role): password_key for database, role, password_key in
             (line.split() for line in (ROOT / "infra/postgres/service-roles.txt").read_text().splitlines()
              if line.strip() and not line.lstrip().startswith("#"))}
    return {name: database_for(name, spec["migration"], pods[WORKLOADS[name]]["containers"][0], roles)
            for name, spec in catalog().items() if spec.get("migration")}


def bootstrap(kube, args, boot, public, private, databases):
    if not all((args.deploy_key, args.argo_install, args.mesh_tools)):
        raise ValueError("Bootstrap requires pinned mesh tools and Argo manifests plus the read-only repo deploy key")
    # Use the upstream rehearsal's local Stripe fixtures. They never authorize live payment requests.
    payment, = [obj for obj in yaml.safe_load_all((ROOT / "deploy/k8s/services/payment-service.yaml").read_text(encoding="utf-8"))
                if obj and obj["kind"] == "Deployment"]
    values = {item["name"]: item.get("value") for item in payment["spec"]["template"]["spec"]["containers"][0]["env"]}
    stripe = {name: values[name] for name in ("PAYMENT_STRIPE_SECRET_KEY", "PAYMENT_STRIPE_PUBLISHABLE_KEY", "PAYMENT_STRIPE_WEBHOOK_SECRETS")}
    if values["SPRING_PROFILES_ACTIVE"] != "dev" or not all(value.endswith("_local_change_me") for value in stripe.values()):
        raise ValueError("Staging requires the repository's paired local Stripe fixtures")
    args.stripe_secret = args.kubeconfig.parent / "stripe-local.yaml"
    args.gitops_secret = args.kubeconfig.parent / "gitops-secret.yaml"
    args.stripe_secret.write_text(yaml.safe_dump(secret("stripe-sandbox-local", "ecommerce", stripe)), encoding="utf-8")
    args.gitops_secret.write_text(yaml.safe_dump(secret("kind-staging-gitops", "argocd", {
        "type": "git", "url": SSH_URL, "sshPrivateKey": args.deploy_key.read_text(encoding="utf-8"),
    }, True)), encoding="utf-8")
    args.mesh_manifests = None
    fit_rehearsal_node(public)
    boot["base"](kube, args, public, private)
    apply = boot["apply"]
    apply(kube, workload_secrets(kube, databases, registry_credentials=False))
    project = resource("AppProject", PROJECT, "argocd", {
        "sourceRepos": [SSH_URL],
        "destinations": [{"server": "https://kubernetes.default.svc", "namespace": ns} for ns in ("ecommerce", "edge")],
        "clusterResourceWhitelist": [],
        "namespaceResourceWhitelist": [{"group": group, "kind": kind} for group, kind in (
            ("apps", "Deployment"), ("batch", "Job"), ("networking.k8s.io", "NetworkPolicy"))],
    }, "argoproj.io/v1alpha1")
    apps = service_apps()
    for app in apps:
        app["spec"]["project"] = PROJECT
        app["spec"]["source"]["repoURL"] = SSH_URL
    apply(kube, [project, *apps])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("phase", choices=("bootstrap", "baseline", "verify"))
    parser.add_argument("--kubeconfig", type=Path, required=True)
    parser.add_argument("--mesh-tools", type=Path)
    parser.add_argument("--argo-install", type=Path)
    parser.add_argument("--deploy-key", type=Path)
    parser.add_argument("--revision")
    parser.add_argument("--before", type=Path)
    parser.add_argument("--service", choices=sorted(WORKLOADS))
    parser.add_argument("--expected-log")
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    args.context = CONTEXT
    sys.path.insert(0, str(REHEARSAL))
    boot = runpy.run_path(str(REHEARSAL / "bootstrap-kind.py"))
    kube = boot["runner"](args.kubeconfig, CONTEXT)
    public, private = runpy.run_path(str(REHEARSAL / "render-stack.py"))["render"]()
    databases = inventory(public)
    if args.phase == "bootstrap":
        bootstrap(kube, args, boot, public, private, databases)
        return
    if not args.output or not SHA.fullmatch(args.revision or ""):
        parser.error("A merged GitOps revision and output file are required")
    if args.phase == "baseline":
        boot["create_connector_job"](kube, public)
        wait_sync(kube, args.revision, WORKLOADS)
        boot["wait_connectors"](kube)
        write_json(args.output, snapshot(kube, databases))
        return
    if not args.service or not args.before or not args.expected_log:
        parser.error("Verification requires a previously captured baseline, one service and its expected log message")
    sync = wait_sync(kube, args.revision, {args.service})
    after = snapshot(kube, databases)
    verify(read_json(args.before), after, args.service, args.service in databases)
    namespace, name = WORKLOADS[args.service]
    if args.expected_log not in kube("-n", namespace, "logs", "deployment/" + name, capture=True):
        raise ValueError("The new Pod did not log the expected source-code change")
    write_json(args.output, {"gitops_revision": args.revision, "changed_service": args.service,
                             "unchanged_workloads": len(WORKLOADS) - 1,
                             "migration_job": f"migration-{args.service}" if args.service in databases else None,
                             "sync": sync, "snapshot": after})


if __name__ == "__main__":
    main()
