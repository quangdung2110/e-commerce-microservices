"""Verify independent service releases on a disposable staging rehearsal cluster."""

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
from dataclasses import dataclass
from urllib.parse import parse_qs, quote, urlsplit

import yaml

from common import ROOT, catalog, read_json, run, sha, write_json
from rehearse_staging import WORKLOADS, release_images, render
from staging_layout import LIVE, app_name, applications, bundle_text, group_path, write_group

REHEARSAL = ROOT / "deploy/gitops/rehearsal"
CONTEXT = "kind-ecommerce-rehearsal-service-pilot"
GIT_SERVER = "service-pilot-git"
GIT_URL = f"git://{GIT_SERVER}.argocd.svc.cluster.local/pilot.git"
REGISTRY_SECRET = "service-pilot-ghcr"


@dataclass(frozen=True)
class Database:
    engine: str
    dsn: str
    host: str
    name: str
    owner: str
    password_key: str
    schema: str

    def migration_env(self, password):
        if self.engine == "flyway":
            return {
                "FLYWAY_URL": self.dsn, "FLYWAY_USER": self.owner, "FLYWAY_PASSWORD": password,
                # Match the application's history even when its schema does not exist yet.
                "FLYWAY_DEFAULT_SCHEMA": self.schema, "FLYWAY_SCHEMAS": self.schema,
            }
        return {"MIGRATE_DATABASE_URL": (
            f"postgres://{quote(self.owner, safe='')}:{quote(password, safe='')}"
            f"@{self.host}:5432/{self.name}?sslmode=disable"
        )}


def database_for(component, engine, container, roles):
    env = {item["name"]: item["value"] for item in container.get("env", []) if "value" in item}
    prefix = component.removesuffix("-service").upper()
    if engine == "flyway":
        prefix = "PAYMENT_DATABASE" if component == "payment-service" else "DB"
        dsn, owner = env[f"{prefix}_URL"], env[f"{prefix}_USERNAME"]
        url = urlsplit(dsn.removeprefix("jdbc:"))
        schema = parse_qs(url.query).get("currentSchema", ["public"])[0].split(",")[0]
        host, name = url.hostname, url.path.lstrip("/")
        if url.port != 5432:
            raise ValueError(f"Unexpected staging database port for {component}")
    else:
        prefix += "_DATABASE"
        host, name, owner = (env[f"{prefix}_{field}"] for field in ("HOST", "NAME", "USERNAME"))
        dsn, schema = "", "public"
    if host not in {"postgres", "postgres-ops"} or (name, owner) not in roles or schema not in {"public", "review"}:
        raise ValueError(f"Invalid staging database routing for {component}")
    return Database(engine, dsn, host, name, owner, roles[name, owner], schema)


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


def service_apps():
    template = resource("Application", "staging-template", "argocd", {
        "project": "default", "source": {"repoURL": GIT_URL, "targetRevision": "main"},
        "destination": {"server": "https://kubernetes.default.svc"},
        "syncPolicy": {"automated": {"prune": True, "selfHeal": True},
                       "syncOptions": ["FailOnSharedResource=true"]},
    }, "argoproj.io/v1alpha1")
    names = {app_name(component): namespace for component, (namespace, _) in WORKLOADS.items()}
    apps = [app for app in applications(template, WORKLOADS) if app["metadata"]["name"] in names]
    for app in apps:
        app["spec"]["destination"]["namespace"] = names[app["metadata"]["name"]]
    return apps


def migration_job(component, deployment, image):
    job_name = f"migration-{component}"
    job = resource("Job", job_name, WORKLOADS[component][0], {
        "backoffLimit": 0, "activeDeadlineSeconds": 600,
        "template": {"metadata": {"labels": {"app.kubernetes.io/name": job_name}}, "spec": {
            "restartPolicy": "Never", "serviceAccountName": deployment["serviceAccountName"],
            "automountServiceAccountToken": False,
            "imagePullSecrets": [{"name": REGISTRY_SECRET}],
            "containers": [{"name": "migrate", "image": image,
                            "env": [{"name": "MIGRATION_SERVICE", "value": component}],
                            "envFrom": [{"secretRef": {"name": job_name}}],
                            "resources": {"requests": {"cpu": "50m", "memory": "128Mi"},
                                          "limits": {"cpu": "1", "memory": "512Mi"}}}],
        }},
    }, "batch/v1")
    job["metadata"]["labels"] = {"delivery.ecommerce/role": "migration"}
    # Keep the completed Job in this rehearsal so the verifier can compare live UIDs.
    job["metadata"]["annotations"] = {"argocd.argoproj.io/hook": "Sync",
                                     "argocd.argoproj.io/sync-wave": "-10",
                                     "argocd.argoproj.io/hook-delete-policy": "BeforeHookCreation"}
    return job


def move_migration_to_job(component, engine, pod):
    if engine == "flyway":
        env = pod["containers"][0]["env"]
        env[:] = [item for item in env if item["name"] != "SPRING_FLYWAY_ENABLED"]
        env.append({"name": "SPRING_FLYWAY_ENABLED", "value": "false"})
        return
    name = component.removesuffix("-service") + "-migrate"
    init = pod.get("initContainers", [])
    migrator, = [item for item in init if item["name"] == name]
    init.remove(migrator)
    if not init:
        pod.pop("initContainers")
    removed_mounts = {mount["name"] for mount in migrator.get("volumeMounts", [])}
    remaining_mounts = {mount["name"] for item in [*init, *pod["containers"]]
                        for mount in item.get("volumeMounts", [])}
    volumes = pod.get("volumes", [])
    volumes[:] = [item for item in volumes if item["name"] not in removed_mounts - remaining_mounts]
    if not volumes:
        pod.pop("volumes", None)


def bundles(public, directory, images, revision):
    source = directory / "stack.yaml"
    source.write_text(yaml.safe_dump_all(public), encoding="utf-8")
    base = directory / "baseline"
    render(source, base, images, revision, revision)
    deployments = list(yaml.safe_load_all((base / "deployments.yaml").read_text(encoding="utf-8")))
    by_key = {key(item): item for item in deployments}
    roles = {(database, role): password_key for database, role, password_key in
             (line.split() for line in (ROOT / "infra/postgres/service-roles.txt").read_text().splitlines()
              if line.strip() and not line.lstrip().startswith("#"))}
    policies = {item["metadata"]["name"]: item for item in yaml.safe_load_all(
        (ROOT / "deploy/mesh/generated/80-networkpolicies.yaml").read_text(encoding="utf-8")) if item}
    databases = {}
    git = directory / "git"
    for component, spec in catalog().items():
        deployment = by_key[WORKLOADS[component]]
        pod = deployment["spec"]["template"]["spec"]
        pod["imagePullSecrets"] = [{"name": REGISTRY_SECRET}]
        objects = [deployment]
        if engine := spec.get("migration"):
            databases[component] = database_for(component, engine, pod["containers"][0], roles)
            move_migration_to_job(component, engine, pod)
            # Reuse the service's staging network access without letting its Service select the Job pods.
            egress = policies[f"allow-data-{component}"]
            egress["metadata"]["name"] = f"allow-data-migration-{component}"
            egress["metadata"].setdefault("annotations", {})["argocd.argoproj.io/sync-wave"] = "-20"
            egress["spec"]["podSelector"]["matchLabels"]["app.kubernetes.io/name"] = f"migration-{component}"
            objects.extend((egress, migration_job(component, pod, images["database-migrations"]["reference"])))
        write_group(git / LIVE, component, objects)
    return git, databases


def git_server(kube, apply):
    labels = {"app": GIT_SERVER}
    apply(kube, [
        resource("Deployment", GIT_SERVER, "argocd", {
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
        resource("Service", GIT_SERVER, "argocd", {
            "selector": labels, "ports": [{"port": 9418, "targetPort": 9418}],
        }),
    ])
    kube("-n", "argocd", "rollout", "status", f"deployment/{GIT_SERVER}", "--timeout=180s")


def publish(git, directory, message=None):
    if message:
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
                    f"deployment/{GIT_SERVER}", "--", "tar", "-xz", "-f", "-", "--no-same-owner", "-C", "/git"],
                   input=archive.getvalue(), check=True)
    return revision


def wait_sync(kube, revision, changed):
    expected = {app_name(component) for component in WORKLOADS}
    rollouts = {app_name(component) for component in changed}
    kube("-n", "argocd", "annotate", "application", *sorted(expected),
         "argocd.argoproj.io/refresh=hard", "--overwrite")
    until = time.monotonic() + 720
    while time.monotonic() < until:
        items = json.loads(kube("-n", "argocd", "get", "application", "-o", "json", capture=True))["items"]
        synced = {}
        for item in items:
            name = item["metadata"]["name"]
            if name not in expected:
                continue
            status = item.get("status", {})
            for condition in status.get("conditions", []):
                if condition["type"] in {"ComparisonError", "InvalidSpecError"}:
                    raise RuntimeError(f"{name}: {condition['message']}")
            operation = status.get("operationState", {})
            operation_revision = operation.get("syncResult", {}).get("revision")
            if operation_revision == revision and operation.get("phase") in {"Failed", "Error"}:
                raise RuntimeError(f"{name} failed to sync: {operation.get('message')}")
            sync = status.get("sync", {})
            healthy = status.get("health", {}).get("status") == "Healthy"
            deployed = operation_revision == revision and operation.get("phase") == "Succeeded"
            if sync.get("revision") == revision and sync.get("status") == "Synced" and healthy and (
                    deployed or name not in rollouts):
                synced[name] = {"revision": revision, "operation": operation}
        if synced.keys() == expected:
            return synced
        time.sleep(5)
    raise TimeoutError(f"Applications did not finish reconciling {revision}: {sorted(expected - synced.keys())}")


def snapshot(kube, databases):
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
                                "complete": obj.get("status", {}).get("completionTime"),
                                "migration": obj["metadata"].get("labels", {}).get("delivery.ecommerce/role") == "migration"}
            for obj in objects if obj["kind"] == "Job"}
    expected_jobs = {f"{WORKLOADS[component][0]}/migration-{component}" for component in databases}
    if expected_jobs != {name for name, job in jobs.items() if job["migration"] and job["complete"]}:
        raise ValueError("Incorrect set of completed staging migration Jobs")
    histories = {component: migration_history(kube, component, db) for component, db in databases.items()}
    return {"workloads": workloads, "jobs": jobs, "migration_histories": histories}


def migration_history(kube, component, db):
    command = ("-n", "data", "exec", f"{db.host}-0", "--", "psql", "-XAt",
               "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", db.name)
    if db.engine == "flyway":
        sql = (f"SELECT version, script, checksum, success FROM {db.schema}.flyway_schema_history "
               "ORDER BY installed_rank")
        expected = "t"
    else:
        sql, expected = "SELECT version, dirty FROM public.schema_migrations", "f"
    history = kube(*command, "-c", sql, capture=True).splitlines()
    if not history or any(row.rsplit("|", 1)[-1] != expected for row in history):
        raise ValueError(f"Invalid staging migration history for {component}")
    return {"schema": db.schema, "rows": history}


def owned_by(resource, owners):
    return any(ref.get("controller") and ref["uid"] in owners
               for ref in resource["metadata"].get("ownerReferences", []))


def pod_state(pod):
    status = pod["status"]
    return {"name": pod["metadata"]["name"], "created_at": pod["metadata"]["creationTimestamp"],
            "ready": any(c["type"] == "Ready" and c["status"] == "True" for c in status.get("conditions", [])),
            "containers": {item["name"]: {"image_id": item["imageID"], "restarts": item["restartCount"]}
                           for item in status.get("containerStatuses", [])}}


def verify(before, after, component, has_migration):
    namespace, name = WORKLOADS[component]
    workload, job = f"{namespace}/{name}", f"{namespace}/migration-{component}"
    changed = {name for name, state in before["workloads"].items() if state != after["workloads"].get(name)}
    if changed != {workload}:
        raise ValueError(f"Expected only {component} to roll out; observed changed workloads: {sorted(changed)}")
    old, new = before["workloads"][workload], after["workloads"][workload]
    if (old["uid"] != new["uid"] or old["generation"] >= new["generation"]
            or old["template_sha256"] == new["template_sha256"] or set(old["pods"]) & set(new["pods"])):
        raise ValueError(f"Expected a new {component} pod under the existing Deployment")
    jobs = {name for name in before["jobs"].keys() | after["jobs"].keys()
            if before["jobs"].get(name) != after["jobs"].get(name)}
    expected_jobs = {job} if has_migration else set()
    if jobs != expected_jobs:
        raise ValueError(f"Unexpected Job changes releasing {component}: {sorted(jobs)}")
    # Argo can replace operationState during self-heal. A new live Job UID and
    # its completion timestamp remain available after that reconciliation.
    if has_migration:
        completed = after["jobs"][job]["complete"]
        if before["jobs"][job]["uid"] == after["jobs"][job]["uid"] or not completed or any(
                pod["created_at"] < completed for pod in new["pods"].values()):
            raise ValueError(f"{component} did not run a fresh migration hook before the new pods")
    if before["migration_histories"] != after["migration_histories"]:
        raise ValueError("A code-only update changed a baseline migration history")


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


def workload_secrets(kube, databases, registry_credentials=True):
    registry = []
    if registry_credentials:
        ghcr = json.dumps({"auths": {"ghcr.io": {"auth": base64.b64encode(
            f"{os.environ['GITHUB_ACTOR']}:{os.environ['GH_TOKEN']}".encode()).decode()}}})
        registry = [secret(REGISTRY_SECRET, ns, {".dockerconfigjson": ghcr}) for ns in ("ecommerce", "edge")]
        for item in registry:
            item["type"] = "kubernetes.io/dockerconfigjson"
    roles = json.loads(kube("-n", "data", "get", "job", "postgres-roles-init", "-o", "json", capture=True))
    role_init = roles["spec"]["template"]["spec"]["containers"][0]
    db_secret_name, = [entry["secretRef"]["name"] for entry in role_init["envFrom"]
                       if entry["secretRef"]["name"].startswith("postgres-service-credentials")]
    db_secret = json.loads(kube("-n", "data", "get", "secret", db_secret_name, "-o", "json", capture=True))
    migrations = []
    for component, db in databases.items():
        password = base64.b64decode(db_secret["data"][db.password_key]).decode()
        migrations.append(secret(f"migration-{component}", WORKLOADS[component][0], db.migration_env(password)))
    return [*registry, *migrations]


def release_candidate(kube, git, directory, evidence, databases, before, candidate):
    component = candidate["component"]
    namespace, name = WORKLOADS[component]
    relative = (LIVE / group_path(component) / "resources.yaml").as_posix()
    branch = "stage-" + component
    base = run(["git", "rev-parse", "HEAD"], cwd=git)
    run(["git", "switch", "-c", branch], cwd=git)
    manifest = git / relative
    objects = list(yaml.safe_load_all(manifest.read_text(encoding="utf-8")))
    deployment, = [item for item in objects if item["kind"] == "Deployment"]
    deployment["spec"]["template"]["spec"]["containers"][0]["image"] = candidate["image"]
    manifest.write_text(bundle_text(objects)["resources.yaml"], encoding="utf-8")
    if run(["git", "diff", "--name-only"], cwd=git) != relative:
        raise ValueError(f"The candidate changed a GitOps manifest outside {component}")
    # Review the candidate branch diff, then merge it to the branch Argo tracks.
    run(["git", "add", "--", relative], cwd=git)
    run(["git", "commit", "-qm", f"Stage the code-only {component} candidate"], cwd=git)
    if run(["git", "diff", "--name-only", base, "HEAD"], cwd=git) != relative:
        raise ValueError("Staging release branch changes more than the selected service")
    run(["git", "switch", "main"], cwd=git)
    run(["git", "merge", "--no-ff", "-qm", f"Deploy the code-only {component} candidate", branch], cwd=git)
    revision = publish(git, directory)
    write_json(evidence / f"{component}-sync.json", wait_sync(kube, revision, {component}))
    after = snapshot(kube, databases)
    after["candidate_log_marker_seen"] = candidate["marker"] in kube(
        "-n", namespace, "logs", f"deployment/{name}", capture=True)
    write_json(evidence / f"{component}-after.json", after)
    verify(before, after, component, component in databases)
    if not after["candidate_log_marker_seen"]:
        raise ValueError(f"The changed source was not observed in the new {component} pod")
    migrations = [f"migration-{component}"] if component in databases else []
    print(f"{component}: one rollout, {len(migrations)} migration Jobs, "
          f"{len(after['workloads']) - 1} peers unchanged.", flush=True)
    return after, {
        "component": component, "changed_source": candidate["source"],
        "candidate_gitops_revision": revision, "candidate_image": candidate["image"],
        "changed_manifest": relative, "rerun_migration_jobs": migrations, "rolled_out": [component],
        "unchanged_workloads": sorted(set(after["workloads"]) - {f"{namespace}/{name}"}),
        "migration_histories_unchanged": True, "candidate_log_marker": candidate["marker"],
    }


def deploy(args, kube, bootstrap, directory):
    apply = bootstrap["apply"]
    candidates = read_json(args.candidates)
    selected = {item["component"] for item in candidates}
    if not selected or not selected <= WORKLOADS.keys() or len(selected) != len(candidates):
        raise ValueError("Expected distinct staging candidates for known components")
    revision, images = release_images(args.baseline_run, directory)
    if run(["git", "diff", "--name-only", revision, "--", "deploy/k8s", "deploy/mesh",
            "deploy/gitops/rehearsal/render-stack.py", *(item["source"] for item in candidates)]):
        raise ValueError("Baseline CI must match the rehearsal manifests and candidate source files")
    public, private = runpy.run_path(str(REHEARSAL / "render-stack.py"))["render"]()
    fit_rehearsal_node(public)
    git, databases = bundles(public, directory, images, revision)
    run(["git", "init", "-q", "-b", "main", str(git)])
    run(["git", "config", "user.name", "Service staging pilot"], cwd=git)
    run(["git", "config", "user.email", "service-pilot@example.invalid"], cwd=git)

    args.gitops_secret, args.stripe_secret = directory / "repo.yaml", directory / "stripe.yaml"
    args.gitops_secret.write_text(yaml.safe_dump(secret(GIT_SERVER, "argocd",
                                                        {"type": "git", "url": GIT_URL}, True)), encoding="utf-8")
    # Payment's dev startup guard accepts the repository's paired placeholders.
    payment, = [item for item in yaml.safe_load_all(
        (ROOT / "deploy/k8s/services/payment-service.yaml").read_text(encoding="utf-8"))
        if item and item["kind"] == "Deployment"]
    payment_env = {item["name"]: item.get("value")
                   for item in payment["spec"]["template"]["spec"]["containers"][0]["env"]}
    stripe = {name: payment_env[name] for name in
              ("PAYMENT_STRIPE_SECRET_KEY", "PAYMENT_STRIPE_PUBLISHABLE_KEY", "PAYMENT_STRIPE_WEBHOOK_SECRETS")}
    if payment_env["SPRING_PROFILES_ACTIVE"] != "dev" or not all(
            value.endswith("_local_change_me") for value in stripe.values()):
        raise ValueError("The isolated rollout rehearsal requires the paired local Stripe fixtures")
    args.stripe_secret.write_text(yaml.safe_dump(secret("stripe-sandbox-local", "ecommerce", stripe)),
                                  encoding="utf-8")
    bootstrap["base"](kube, args, public, private)
    apply(kube, workload_secrets(kube, databases))
    git_server(kube, apply)
    baseline_git = publish(git, directory, "Bootstrap one staging application per service")
    apply(kube, service_apps())
    bootstrap["create_connector_job"](kube, public)
    baseline_sync = wait_sync(kube, baseline_git, WORKLOADS.keys())
    write_json(args.evidence / "baseline-sync.json", baseline_sync)
    bootstrap["wait_connectors"](kube)
    before = snapshot(kube, databases)
    write_json(args.evidence / "before.json", before)
    proof = {
        "kind": "isolated-staging-rehearsal", "baseline_ci_run": args.baseline_run,
        "baseline_source": revision, "baseline_gitops_revision": baseline_git,
        "applications": {component: app_name(component) for component in sorted(WORKLOADS)},
        "migration_engines": {component: db.engine for component, db in sorted(databases.items())}, "cases": [],
    }
    for candidate in candidates:
        before, result = release_candidate(kube, git, directory, args.evidence, databases, before, candidate)
        proof["cases"].append(result)
        write_json(args.evidence / "proof.json", proof)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--kubeconfig", type=Path, required=True)
    parser.add_argument("--mesh-tools", type=Path, required=True)
    parser.add_argument("--argo-install", type=Path, required=True)
    parser.add_argument("--baseline-run", required=True)
    parser.add_argument("--candidates", type=Path, required=True, help="List of preloaded code-only candidates")
    parser.add_argument("--evidence", type=Path, required=True)
    args = parser.parse_args()
    args.context, args.mesh_manifests = CONTEXT, None
    os.environ["KUBECONFIG"] = str(args.kubeconfig.resolve())
    sys.path.insert(0, str(REHEARSAL))
    bootstrap = runpy.run_path(str(REHEARSAL / "bootstrap-kind.py"))
    kube = bootstrap["runner"](args.kubeconfig, CONTEXT)
    args.evidence.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="service-staging-pilot-") as directory:
        deploy(args, kube, bootstrap, Path(directory))


if __name__ == "__main__":
    main()
