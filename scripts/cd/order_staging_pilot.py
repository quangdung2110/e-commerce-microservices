"""Exercise an independent Order release on a disposable staging rehearsal cluster."""

import argparse
import base64
import io
import json
import os
from pathlib import Path
import runpy
import subprocess
import sys
import tarfile
import tempfile
import time

import yaml

from common import ROOT, run, sha, write_json
from rehearse_staging import WORKLOADS, release_images, render

REHEARSAL = ROOT / "deploy/gitops/rehearsal"
CONTEXT = "kind-ecommerce-rehearsal-order-pilot"
ORDER = ("ecommerce", "order-service")
JOB = "migration-order-service"
GIT_URL = "git://order-pilot-git.argocd.svc.cluster.local/pilot.git"
ORDER_APP = "staging-pilot-order"
PEERS_APP = "staging-pilot-peers"
MARKER = "Order staging pilot candidate"


def key(obj):
    return obj["metadata"].get("namespace"), obj["metadata"]["name"]


def secret(name, namespace, data, repository=False):
    resource = {
        "apiVersion": "v1", "kind": "Secret", "metadata": {"name": name, "namespace": namespace},
        "data": {key: base64.b64encode(value.encode()).decode() for key, value in data.items()},
    }
    if repository:
        resource["metadata"]["labels"] = {"argocd.argoproj.io/secret-type": "repository"}
    return resource


def resource(kind, name, namespace, spec, api="v1"):
    return {"apiVersion": api, "kind": kind, "metadata": {"name": name, "namespace": namespace}, "spec": spec}


def application(name, path):
    return resource("Application", name, "argocd", {
        "project": "default",
        "source": {"repoURL": GIT_URL, "targetRevision": "main", "path": path},
        "destination": {"server": "https://kubernetes.default.svc", "namespace": "ecommerce"},
        "syncPolicy": {"automated": {"prune": True, "selfHeal": True},
                       "syncOptions": ["FailOnSharedResource=true"]},
    }, "argoproj.io/v1alpha1")


def order_migration(image):
    job = resource("Job", JOB, ORDER[0], {
        "backoffLimit": 0, "activeDeadlineSeconds": 600,
        "template": {"metadata": {"labels": {"app.kubernetes.io/name": JOB}}, "spec": {
            "restartPolicy": "Never", "serviceAccountName": ORDER[1], "automountServiceAccountToken": False,
            "imagePullSecrets": [{"name": "order-pilot-ghcr"}],
            "containers": [{"name": "migrate", "image": image,
                            "env": [{"name": "MIGRATION_SERVICE", "value": ORDER[1]}],
                            "envFrom": [{"secretRef": {"name": "order-pilot-migration"}}],
                            "resources": {"requests": {"cpu": "100m", "memory": "128Mi"},
                                          "limits": {"cpu": "1", "memory": "512Mi"}}}],
        }},
    }, "batch/v1")
    job["metadata"]["labels"] = {"delivery.ecommerce/role": "migration"}
    # Keep the completed Job in this rehearsal so the verifier can compare live UIDs.
    job["metadata"]["annotations"] = {"argocd.argoproj.io/hook": "Sync",
                                     "argocd.argoproj.io/sync-wave": "-10",
                                     "argocd.argoproj.io/hook-delete-policy": "BeforeHookCreation"}
    return job


def bundles(public, directory, images, revision):
    source = directory / "stack.yaml"
    source.write_text(yaml.safe_dump_all(public), encoding="utf-8")
    base = directory / "baseline"
    render(source, base, images, revision, revision)
    deployments = list(yaml.safe_load_all((base / "deployments.yaml").read_text(encoding="utf-8")))
    order, = [item for item in deployments if key(item) == ORDER]
    for item in deployments:
        item["spec"]["template"]["spec"]["imagePullSecrets"] = [{"name": "order-pilot-ghcr"}]
    container = order["spec"]["template"]["spec"]["containers"][0]
    container["env"] = [env for env in container["env"] if env["name"] != "SPRING_FLYWAY_ENABLED"]
    container["env"].append({"name": "SPRING_FLYWAY_ENABLED", "value": "false"})
    git = directory / "git"
    for scope, objects in (
        ("peers", [item for item in deployments if key(item) != ORDER]),
        ("order", [order, order_migration(images["database-migrations"]["reference"])]),
    ):
        folder = git / scope
        folder.mkdir(parents=True)
        (folder / "deployments.yaml").write_text(yaml.safe_dump_all(objects, sort_keys=False), encoding="utf-8")
        (folder / "kustomization.yaml").write_text(
            "apiVersion: kustomize.config.k8s.io/v1beta1\nkind: Kustomization\nresources: [deployments.yaml]\n",
            encoding="utf-8")
    return git


def git_server(kube, apply):
    labels = {"app": "order-pilot-git"}
    apply(kube, [
        resource("Deployment", "order-pilot-git", "argocd", {
            "replicas": 1, "selector": {"matchLabels": labels},
            "template": {"metadata": {"labels": labels}, "spec": {
                "securityContext": {"fsGroup": 999},
                "volumes": [{"name": "repositories", "emptyDir": {}}],
                "containers": [{"name": "git", "image": "quay.io/argoproj/argocd:v3.6.3",
                                "command": ["git", "daemon", "--reuseaddr", "--export-all",
                                            "--base-path=/git", "--listen=0.0.0.0", "/git"],
                                "readinessProbe": {"tcpSocket": {"port": 9418}},
                                "volumeMounts": [{"name": "repositories", "mountPath": "/git"}]}],
            }},
        }, "apps/v1"),
        resource("Service", "order-pilot-git", "argocd", {
            "selector": labels, "ports": [{"port": 9418, "targetPort": 9418}],
        }),
    ])
    kube("-n", "argocd", "rollout", "status", "deployment/order-pilot-git", "--timeout=180s")


def publish(git, directory, message):
    run(["git", "add", "."], cwd=git)
    run(["git", "commit", "-qm", message], cwd=git)
    revision = run(["git", "rev-parse", "HEAD"], cwd=git)
    bare = directory / "pilot.git"
    if bare.exists():
        run(["git", "push", str(bare), "main"], cwd=git)
    else:
        run(["git", "clone", "--bare", str(git), str(bare)])
    # Publish only the non-secret staging manifests. The Git directory stays inside kind.
    archive = io.BytesIO()
    with tarfile.open(fileobj=archive, mode="w:gz") as tar:
        tar.add(bare, arcname="pilot.git")
    subprocess.run(["kubectl", "--context", CONTEXT, "-n", "argocd", "exec", "-i",
                    "deployment/order-pilot-git", "--", "tar", "-xz", "-f", "-", "--no-same-owner", "-C", "/git"],
                   input=archive.getvalue(), check=True)
    return revision


def wait_sync(kube, name, revision, rollout=True):
    kube("-n", "argocd", "annotate", "application", name, "argocd.argoproj.io/refresh=hard", "--overwrite")
    until = time.monotonic() + 720
    while time.monotonic() < until:
        item = json.loads(kube("-n", "argocd", "get", "application", name, "-o", "json", capture=True))
        status = item.get("status", {})
        for condition in status.get("conditions", []):
            if condition["type"] in {"ComparisonError", "InvalidSpecError"}:
                raise RuntimeError(f"{name}: {condition['message']}")
        operation = status.get("operationState", {})
        operation_revision = operation.get("syncResult", {}).get("revision")
        if operation_revision == revision:
            if operation.get("phase") in {"Failed", "Error"}:
                raise RuntimeError(f"{name} failed to sync: {operation.get('message')}")
        sync = status.get("sync", {})
        healthy = status.get("health", {}).get("status") == "Healthy"
        deployed = operation_revision == revision and operation.get("phase") == "Succeeded"
        if sync.get("revision") == revision and sync.get("status") == "Synced" and healthy and (deployed or not rollout):
            return operation
        time.sleep(5)
    raise TimeoutError(f"{name} did not finish sync of {revision}")


def snapshot(kube):
    objects = json.loads(kube("get", "deploy,rs,pod,job", "-A", "-o", "json", capture=True))["items"]
    workloads = {}
    for item in objects:
        if item["kind"] != "Deployment" or key(item) not in WORKLOADS.values():
            continue
        meta, spec, status = item["metadata"], item["spec"], item["status"]
        if status.get("readyReplicas") != spec["replicas"] or status.get("observedGeneration") != meta["generation"]:
            raise ValueError(f"Deployment {key(item)} is not ready at its current generation")
        replica_sets = {obj["metadata"]["uid"] for obj in objects if obj["kind"] == "ReplicaSet"
                        and owned_by(obj, {meta["uid"]})}
        pods = {obj["metadata"]["uid"]: pod_state(obj) for obj in objects if obj["kind"] == "Pod"
                and owned_by(obj, replica_sets) and not obj["metadata"].get("deletionTimestamp")}
        if len(pods) != spec["replicas"] or not all(pod["ready"] for pod in pods.values()):
            raise ValueError(f"Deployment {key(item)} does not have the expected ready pods")
        workloads["/".join(key(item))] = {"uid": meta["uid"], "generation": meta["generation"],
                                         "template_sha256": sha(spec["template"]), "pods": pods,
                                         "replica_sets": sorted(replica_sets)}
    if set(workloads) != {"/".join(workload) for workload in WORKLOADS.values()}:
        raise ValueError("Incomplete rehearsal workload inventory")
    jobs = {"/".join(key(obj)): {"uid": obj["metadata"]["uid"],
                                "complete": obj["status"].get("completionTime")}
            for obj in objects if obj["kind"] == "Job"}
    history = kube("-n", "data", "exec", "postgres-ops-0", "--", "psql", "-XAt",
                   "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "order_service", "-c",
                   "SELECT version, script, checksum, success FROM flyway_schema_history ORDER BY installed_rank",
                   capture=True).splitlines()
    return {"workloads": workloads, "jobs": jobs, "order_flyway_history": history}


def owned_by(resource, owners):
    return any(ref.get("controller") and ref["uid"] in owners
               for ref in resource["metadata"].get("ownerReferences", []))


def pod_state(pod):
    status = pod["status"]
    return {"name": pod["metadata"]["name"], "created_at": pod["metadata"]["creationTimestamp"],
            "ready": any(c["type"] == "Ready" and c["status"] == "True" for c in status.get("conditions", [])),
            "containers": {item["name"]: {"image_id": item["imageID"], "restarts": item["restartCount"]}
                           for item in status.get("containerStatuses", [])}}


def verify(before, after, operation):
    order, job = "/".join(ORDER), f"{ORDER[0]}/{JOB}"
    changed = {name for name, state in before["workloads"].items() if state != after["workloads"].get(name)}
    if changed != {order}:
        raise ValueError(f"Expected only Order to roll out; observed changed workloads: {sorted(changed)}")
    old, new = before["workloads"][order], after["workloads"][order]
    if (old["uid"] != new["uid"] or old["generation"] >= new["generation"]
            or old["template_sha256"] == new["template_sha256"] or set(old["pods"]) & set(new["pods"])):
        raise ValueError("Expected a new Order pod under the existing Deployment")
    jobs = {name for name in before["jobs"].keys() | after["jobs"].keys()
            if before["jobs"].get(name) != after["jobs"].get(name)}
    if jobs != {job} or before["jobs"][job]["uid"] == after["jobs"][job]["uid"]:
        raise ValueError(f"Expected only the Order migration Job to be recreated; observed {sorted(jobs)}")
    hooks = [item for item in operation["syncResult"]["resources"] if item.get("hookType") == "Sync"]
    if [(item["name"], item["hookPhase"]) for item in hooks] != [(JOB, "Succeeded")]:
        raise ValueError("Argo CD did not record one successful Order migration hook")
    completed = after["jobs"][job]["complete"]
    if not completed or any(pod["created_at"] < completed for pod in new["pods"].values()):
        raise ValueError("Order pods appeared before the migration completed")
    if not before["order_flyway_history"] or before["order_flyway_history"] != after["order_flyway_history"]:
        raise ValueError("A code-only update changed or skipped the baseline Flyway history")


def fit_rehearsal_node(resources):
    # Keep limits and probes from the staging rehearsal. Its aggregate scheduler requests
    # plus Istio and the kind control plane can exceed the four CPUs of a hosted runner.
    for item in resources:
        if item["kind"] not in {"Deployment", "StatefulSet"}:
            continue
        for container in item["spec"]["template"]["spec"]["containers"]:
            requests = container.get("resources", {}).get("requests", {})
            if "cpu" in requests:
                cpu = str(requests["cpu"])
                millicores = float(cpu[:-1]) if cpu.endswith("m") else float(cpu) * 1000
                if millicores > 50:
                    requests["cpu"] = "50m"


def deploy(args, kube, bootstrap, directory):
    apply = bootstrap["apply"]
    revision, images = release_images(args.baseline_run, directory)
    if run(["git", "diff", "--name-only", revision, "--", "deploy/k8s", "deploy/mesh",
            "deploy/gitops/rehearsal/render-stack.py", "java/services/order-service"]):
        raise ValueError("Baseline CI must match the rehearsal manifests and unmodified Order source")
    public, private = runpy.run_path(str(REHEARSAL / "render-stack.py"))["render"]()
    fit_rehearsal_node(public)
    git = bundles(public, directory, images, revision)
    run(["git", "init", "-q", "-b", "main", str(git)])
    run(["git", "config", "user.name", "Order staging pilot"], cwd=git)
    run(["git", "config", "user.email", "order-pilot@example.invalid"], cwd=git)

    args.gitops_secret, args.stripe_secret = directory / "repo.yaml", directory / "stripe.yaml"
    args.gitops_secret.write_text(yaml.safe_dump(secret("order-pilot-git", "argocd",
                                                        {"type": "git", "url": GIT_URL}, True)), encoding="utf-8")
    args.stripe_secret.write_text(yaml.safe_dump(secret("stripe-sandbox-local", "ecommerce", {
        "PAYMENT_STRIPE_SECRET_KEY": "sk_test_order_pilot",
        "PAYMENT_STRIPE_PUBLISHABLE_KEY": "pk_test_order_pilot",
        "PAYMENT_STRIPE_WEBHOOK_SECRETS": "whsec_order_pilot",
    })), encoding="utf-8")
    bootstrap["base"](kube, args, public, private)
    ghcr = json.dumps({"auths": {"ghcr.io": {"auth": base64.b64encode(
        f"{os.environ['GITHUB_ACTOR']}:{os.environ['GH_TOKEN']}".encode()).decode()}}})
    registry = [secret("order-pilot-ghcr", ns, {".dockerconfigjson": ghcr}) for ns in ("ecommerce", "edge")]
    for item in registry:
        item["type"] = "kubernetes.io/dockerconfigjson"
    roles = json.loads(kube("-n", "data", "get", "job", "postgres-roles-init", "-o", "json", capture=True))
    role_init = roles["spec"]["template"]["spec"]["containers"][0]
    db_secret_name, = [entry["secretRef"]["name"] for entry in role_init["envFrom"]
                       if entry["secretRef"]["name"].startswith("postgres-service-credentials")]
    db_secret = json.loads(kube("-n", "data", "get", "secret", db_secret_name, "-o", "json", capture=True))
    order_password = base64.b64decode(db_secret["data"]["PG_PASSWORD_ORDER_SERVICE"]).decode()
    # The rehearsal mesh already permits the Order service account to access postgres-ops.
    # Give Job pods equivalent egress without letting the Order Service select those pods.
    policies = ROOT / "deploy/mesh/generated/80-networkpolicies.yaml"
    egress, = [obj for obj in yaml.safe_load_all(policies.read_text(encoding="utf-8"))
               if obj and obj["metadata"]["name"] == "allow-data-order-service"]
    egress["metadata"]["name"] = "allow-data-order-pilot-migration"
    egress["spec"]["podSelector"]["matchLabels"]["app.kubernetes.io/name"] = JOB
    apply(kube, [*registry, egress, secret("order-pilot-migration", ORDER[0], {
        "FLYWAY_URL": "jdbc:postgresql://postgres-ops:5432/order_service",
        "FLYWAY_USER": "order_service", "FLYWAY_PASSWORD": order_password,
    })])
    git_server(kube, apply)
    baseline_git = publish(git, directory, "Bootstrap Order and its peers")
    apply(kube, [application(PEERS_APP, "peers"), application(ORDER_APP, "order")])
    wait_sync(kube, ORDER_APP, baseline_git)
    bootstrap["start_connectors"](kube, public)
    wait_sync(kube, PEERS_APP, baseline_git)
    before = snapshot(kube)
    write_json(args.evidence / "before.json", before)

    manifest = git / "order/deployments.yaml"
    objects = list(yaml.safe_load_all(manifest.read_text(encoding="utf-8")))
    order, = [item for item in objects if item["kind"] == "Deployment"]
    order["spec"]["template"]["spec"]["containers"][0]["image"] = args.candidate
    manifest.write_text(yaml.safe_dump_all(objects, sort_keys=False), encoding="utf-8")
    if run(["git", "diff", "--name-only"], cwd=git) != "order/deployments.yaml":
        raise ValueError("The candidate changed a GitOps manifest outside Order")
    candidate_git = publish(git, directory, "Deploy the code-only Order candidate")
    operation = wait_sync(kube, ORDER_APP, candidate_git)
    peer_operation = wait_sync(kube, PEERS_APP, candidate_git, rollout=False)
    after = snapshot(kube)
    write_json(args.evidence / "after.json", after)
    write_json(args.evidence / "order-sync.json", operation)
    write_json(args.evidence / "peer-sync.json", peer_operation)
    verify(before, after, operation)
    if MARKER not in kube("-n", ORDER[0], "logs", "deployment/order-service", capture=True):
        raise ValueError("The changed Java source was not observed in the new Order pod")
    write_json(args.evidence / "proof.json", {
        "kind": "isolated-staging-rehearsal", "baseline_ci_run": args.baseline_run,
        "baseline_source": revision, "baseline_gitops_revision": baseline_git,
        "candidate_gitops_revision": candidate_git, "candidate_image": args.candidate,
        "rerun_migration_jobs": [JOB], "rolled_out": [ORDER[1]],
        "unchanged_workloads": sorted(set(after["workloads"]) - {"/".join(ORDER)}),
        "order_flyway_history_unchanged": True, "candidate_log_marker": MARKER,
    })
    print(f"Only {JOB} and {ORDER[1]} ran again. {len(after['workloads']) - 1} peers were unchanged.", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--kubeconfig", type=Path, required=True)
    parser.add_argument("--mesh-tools", type=Path, required=True)
    parser.add_argument("--argo-install", type=Path, required=True)
    parser.add_argument("--baseline-run", required=True)
    parser.add_argument("--candidate", required=True, help="Preloaded candidate image with a unique tag")
    parser.add_argument("--evidence", type=Path, required=True)
    args = parser.parse_args()
    args.context, args.mesh_manifests = CONTEXT, None
    os.environ["KUBECONFIG"] = str(args.kubeconfig.resolve())
    sys.path.insert(0, str(REHEARSAL))
    bootstrap = runpy.run_path(str(REHEARSAL / "bootstrap-kind.py"))
    kube = bootstrap["runner"](args.kubeconfig, CONTEXT)
    args.evidence.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="order-staging-pilot-") as directory:
        deploy(args, kube, bootstrap, Path(directory))


if __name__ == "__main__":
    main()
