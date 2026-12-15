"""Verify the merged staging PR, independently reconciled services, and sandbox checks."""
import argparse
import base64
import json
import os
from pathlib import Path
import time
import urllib.error
import urllib.request

import progressive

from common import SHA, catalog, now, read_json, run, write_json
from delivery import gitops_environment
from observe import argo_get, contains_configuration, managed_objects, require_platform
from render import validate_config
from staging_layout import CHECKS, LIVE, SHARED, STATE, app_name, group_path, read_group, state_hash

import yaml


def wait_for_merge(config, pr, state, deadline):
    number = pr.rstrip("/").rsplit("/", 1)[-1]
    if not number.isdigit():
        raise ValueError("Invalid generated GitOps PR")
    env = gitops_environment()
    repo = config["gitops_repository"]
    while time.monotonic() < deadline:
        result = json.loads(run(["gh", "pr", "view", number, "--repo", repo,
                                 "--json", "state,mergeCommit"], env=env))
        if result["state"] == "CLOSED":
            raise ValueError("The staging GitOps PR closed without merging")
        if result["state"] == "MERGED":
            revision = result["mergeCommit"]["oid"]
            if not SHA.fullmatch(revision):
                raise ValueError("Missing GitOps merge revision")
            path = (LIVE / STATE).as_posix()
            file = json.loads(run(["gh", "api", f"repos/{repo}/contents/{path}?ref={revision}"], env=env))
            if json.loads(base64.b64decode(file["content"])) != state:
                raise ValueError("Merged GitOps revision is not the staging release under verification")
            return revision
        time.sleep(5)
    raise TimeoutError("The staging GitOps PR did not merge")


def sync_checks(base, token, revision):
    name = app_name(CHECKS)
    request = urllib.request.Request(
        base.rstrip("/") + "/api/v1/applications/" + name + "/sync",
        # Sync the configured branch using the project's sync-only token.
        data=json.dumps({"prune": True, "project": "ecommerce-staging"}).encode(),
        headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"},
        method="POST",
    )
    try:
        with urllib.request.urlopen(request, timeout=20) as response:
            operation = json.load(response).get("operation", {}).get("sync", {})
            if operation.get("revision") != revision:
                raise RuntimeError("Staging checks started at an unexpected GitOps revision")
    except urllib.error.HTTPError as error:
        raise RuntimeError(f"Staging checks sync request failed with HTTP {error.code}") from None


def sync_status(base, token, group, revision, require_operation=False, hook=None):
    path = "/api/v1/applications/" + app_name(group)
    app = argo_get(base, path + "?refresh=normal", token)
    if app.get("spec", {}).get("source", {}).get("path") != (LIVE / group_path(group)).as_posix():
        raise ValueError(f"Argo CD Application {group} is not configured for its staging bundle")
    status = app.get("status", {})
    sync = status.get("sync", {})
    operation = status.get("operationState", {})
    result = operation.get("syncResult", {})
    if result.get("revision") == revision and operation.get("phase") in {"Failed", "Error"}:
        raise RuntimeError(f"The staging sync failed for {group}")
    if (sync.get("revision") != revision or sync.get("status") != "Synced"
            or status.get("health", {}).get("status") != "Healthy"):
        return False
    if require_operation and (result.get("revision") != revision or operation.get("phase") != "Succeeded"):
        return False
    return hook is None or any(item.get("kind") == "Job" and item.get("name") == hook
                               and item.get("hookPhase") == "Succeeded" for item in result.get("resources", []))


def confirm_resources(base, token, gitops, group):
    expected = list(yaml.safe_load_all(read_group(gitops / LIVE, group)["resources.yaml"]))
    live = managed_objects(argo_get(base, "/api/v1/applications/" + app_name(group) + "/managed-resources", token))
    for obj in expected:
        kind, meta = obj["kind"], obj["metadata"]
        if kind == "Job":
            continue
        actual = live.get((kind, meta["name"]), {})
        if (actual.get("metadata", {}).get("namespace") != meta["namespace"]
                or not contains_configuration(actual.get("metadata", {}).get("labels", {}), meta.get("labels", {}))
                or any(not contains_configuration(actual.get(key), obj[key]) for key in ("spec", "data") if key in obj)):
            return False
        if kind in {"Deployment", "Rollout"}:
            status = actual.get("status", {})
            replicas = obj["spec"]["replicas"]
            if (status.get("readyReplicas") != replicas or status.get("updatedReplicas") != replicas
                    or int(status.get("observedGeneration", 0)) < actual["metadata"]["generation"]):
                return False
    return True


def wait_ready(base, token, gitops, groups, revision, changed, hooks, deadline):
    pending = set(groups)
    while pending and time.monotonic() < deadline:
        for group in sorted(pending):
            if (sync_status(base, token, group, revision, group in changed, hooks.get(group))
                    and confirm_resources(base, token, gitops, group)):
                pending.remove(group)
        if pending:
            time.sleep(5)
    if pending:
        raise TimeoutError("Staging Applications did not reach the merged revision: " + ", ".join(sorted(pending)))


def preflight(config):
    validate_config(config, activation=True)
    require_platform(config, "staging")
    base, token = config["argocd_url"], os.environ["ARGOCD_AUTH_TOKEN"]
    project = "ecommerce-staging"
    apps = argo_get(base, "/api/v1/applications?project=" + project, token)
    by_name = {app["metadata"]["name"]: app for app in apps.get("items", [])}
    if project in by_name:
        raise ValueError("Retire the legacy staging Application without pruning workloads before split staging")
    for group in (SHARED, *catalog(), CHECKS):
        spec = by_name.get(app_name(group), {}).get("spec", {})
        source = spec.get("source", {})
        profile = config["environments"]["staging"]
        if (spec.get("project") != project or source.get("path") != (LIVE / group_path(group)).as_posix()
                or source.get("repoURL") != f"https://github.com/{config['gitops_repository']}.git"
                or source.get("targetRevision") != "main"
                or spec.get("destination") != {"server": profile["cluster_server"], "namespace": profile["namespace"]}
                or ("automated" in spec.get("syncPolicy", {})) != (group != CHECKS)):
            raise ValueError(f"Apply the staging bootstrap for {app_name(group)} before enabling delivery")
    argo_get(base, "/api/v1/applications/" + app_name(CHECKS), os.environ["ARGOCD_STAGING_CHECKS_TOKEN"])


def verify(config, gitops, candidate):
    validate_config(config, activation=True)
    state = candidate["state"]
    if state != read_json(gitops / LIVE / STATE) or state["state_sha256"] != state_hash(state):
        raise ValueError("Staging candidate state has changed")
    profile = config["environments"]["staging"]
    timeout = 2700 if progressive.canary_enabled(profile) else 1800
    deadline = time.monotonic() + timeout
    revision = wait_for_merge(config, candidate["pull_request"], state, deadline)
    base, token = config["argocd_url"], os.environ["ARGOCD_AUTH_TOKEN"]
    changed = set(state["changed_groups"])
    components = catalog()
    hooks = {name: f"migration-{name}" for name in changed & components.keys() if components[name].get("migration")}
    wait_ready(base, token, gitops, {SHARED, *components}, revision, changed, hooks, deadline)
    require_platform(config, "staging")

    repo = config["gitops_repository"]
    ref = json.loads(run(["gh", "api", f"repos/{repo}/git/ref/heads/main"], env=gitops_environment()))
    if ref["object"]["sha"] != revision:
        raise RuntimeError("GitOps main moved before staging checks; the release cannot be proven")
    checks_token = os.environ["ARGOCD_STAGING_CHECKS_TOKEN"]
    sync_checks(base, checks_token, revision)
    wait_ready(base, checks_token, gitops, {CHECKS}, revision, {CHECKS}, {CHECKS: state["verification_job"]}, deadline)

    proof = {
        "schema_version": 1, "environment": "staging-services", "release_id": state["release_id"],
        "source_revision": state["source_revision"], "gitops_revision": revision,
        "source_ci_run": state["source_run_id"], "state_sha256": state["state_sha256"],
        "applications": sorted(app_name(group) for group in components), "migration_hooks": hooks,
        "changed_services": sorted(changed & components.keys()), "verification_job": state["verification_job"],
        "verified_at": now(),
    }
    if progressive.enabled(profile) and progressive.settings(profile)["slo"].get("enforce"):
        from slo import evaluate_profile
        proof["slo"] = evaluate_profile(profile, state)
        if proof["slo"]["result"] != "passed":
            raise RuntimeError("Staging SLO assessment failed")
    return proof


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", required=True, type=Path)
    parser.add_argument("--preflight", action="store_true")
    for flag in ("gitops", "candidate", "output"):
        parser.add_argument("--" + flag, type=Path)
    args = parser.parse_args()
    config = read_json(args.config)
    if args.preflight:
        preflight(config)
    elif args.gitops and args.candidate and args.output:
        write_json(args.output, verify(config, args.gitops, read_json(args.candidate)))
    else:
        parser.error("--gitops, --candidate and --output are required for verification")

