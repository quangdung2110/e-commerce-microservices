"""Shared GitOps paths, Application ownership, and staging release validation."""
import copy
import json
from pathlib import Path
import re
import subprocess

import yaml

from common import SHA, catalog, read_json, sha, validate_manifest

LIVE = Path("environments/staging-services")
HISTORY = Path("staging-releases")
STATE = "state.json"
SHARED = "shared"
CHECKS = "checks"
FILES = {"resources.yaml", "kustomization.yaml"}
KUSTOMIZATION = {
    "apiVersion": "kustomize.config.k8s.io/v1beta1",
    "kind": "Kustomization",
    "resources": ["resources.yaml"],
}


def group_path(group):
    return Path(group) if group in {SHARED, CHECKS} else Path("services") / group


def app_name(group):
    return "ecommerce-staging-" + group


def applications(template, components):
    result = []
    for group in (SHARED, *sorted(components), CHECKS):
        app = copy.deepcopy(template)
        app["metadata"]["name"] = app_name(group)
        source = app["spec"]["source"]
        source["path"] = (LIVE / group_path(group)).as_posix()
        if group == CHECKS:
            # The workflow runs checks at the proven revision, after the selected workloads are Ready.
            app["spec"]["syncPolicy"].pop("automated")
        result.append(app)
    return result


def bundle_text(objects):
    return {
        "resources.yaml": yaml.safe_dump_all(objects, sort_keys=False),
        "kustomization.yaml": yaml.safe_dump(KUSTOMIZATION, sort_keys=False),
    }


def write_group(root, group, objects):
    folder = root / group_path(group)
    folder.mkdir(parents=True, exist_ok=True)
    for name, content in bundle_text(objects).items():
        (folder / name).write_text(content, encoding="utf-8", newline="\n")


def group_hash(files):
    return sha(files)


def read_group(root, group):
    folder = root / group_path(group)
    if folder.is_symlink() or not folder.is_dir() or {p.name for p in folder.iterdir()} != FILES:
        raise ValueError(f"Invalid staging bundle for {group}")
    files = {}
    for name in FILES:
        path = folder / name
        if path.is_symlink() or not path.is_file():
            raise ValueError(f"Invalid staging bundle file for {group}")
        files[name] = path.read_bytes().decode("utf-8")
    if yaml.safe_load(files["kustomization.yaml"]) != KUSTOMIZATION:
        raise ValueError(f"Staging bundle for {group} may only load its own resources")
    return files


def load_state(gitops):
    path = Path(gitops) / LIVE / STATE
    return read_json(path) if path.exists() else None


def state_hash(state):
    return sha({key: value for key, value in state.items() if key != "state_sha256"})


def validate_staging(root, config, base, paths, author, same_repository):
    live = root / LIVE
    if not live.exists():
        if any(path.startswith((LIVE.as_posix() + "/", HISTORY.as_posix() + "/")) for path in paths):
            if paths != [(HISTORY / ".gitkeep").as_posix()]:
                raise ValueError("Staging release history requires an active staging state")
        return
    if live.is_symlink() or any(path.startswith("environments/staging/") for path in paths):
        raise ValueError("The legacy staging bundle is frozen after switching to split staging")
    components = catalog()
    groups = set(components) | {SHARED, CHECKS}
    state = read_json(live / STATE)
    if (state["schema_version"] != 1 or state["state_sha256"] != state_hash(state)
            or not re.fullmatch(r"[a-z0-9-]{1,90}", state["release_id"])):
        raise ValueError("Invalid staging release state")
    archive = root / HISTORY / state["release_id"]
    if archive.is_symlink() or (archive / STATE).read_bytes() != (live / STATE).read_bytes():
        raise ValueError("Staging state differs from its frozen release")
    manifest = read_json(archive / "manifest.json")
    images = validate_manifest(manifest, config["source_repository"])
    migrations = {name for name, item in components.items() if item.get("migration")}
    if (state["source_revision"] != manifest["revision"] or str(state["source_run_id"]) != str(manifest["run_id"])
            or not SHA.fullmatch(state["configuration_revision"])
            or set(state["groups"]) != groups or set(state["services"]) != set(components)
            or set(state["migrations"]) != migrations or state["profile_sha256"] != sha(read_json(archive / "profile.json"))):
        raise ValueError("Staging manifest or profile binding mismatch")
    changed = set(state["changed_groups"])
    if not changed <= groups:
        raise ValueError("Unexpected staging group selection")
    if ({p.name for p in live.iterdir()} != {STATE, SHARED, CHECKS, "services"}
            or {p.name for p in (live / "services").iterdir()} != set(components)):
        raise ValueError("Unexpected active staging paths")
    if ({p.name for p in archive.iterdir()} != {STATE, "manifest.json", "profile.json", *(group_path(x).parts[0] for x in changed)}
            or (any(x in components for x in changed)
                and {p.name for p in (archive / "services").iterdir()} != changed & components.keys())):
        raise ValueError("Unexpected frozen staging paths")

    active_change = any(path.startswith(LIVE.as_posix() + "/") for path in paths)
    history_change = any(path.startswith(HISTORY.as_posix() + "/") for path in paths)
    if base and (active_change or history_change):
        if state["profile_sha256"] != sha(config["environments"]["staging"]):
            raise ValueError("A new staging release must use the reviewed staging profile")
        if author is not None and (not same_repository or author != config["gitops_bot_login"]):
            raise ValueError("Staging releases must originate from the delivery GitHub App PR")
        if any(path.startswith("environments/production/") for path in paths):
            raise ValueError("A split staging release cannot change active production")
        previous_result = subprocess.run(["git", "show", f"{base}:{(LIVE / STATE).as_posix()}"],
                                         cwd=root, capture_output=True, check=False)
        previous = json.loads(previous_result.stdout) if previous_result.returncode == 0 else None
        prior_hashes = previous["groups"] if previous else {}
        if (state["previous_state"] != (previous and previous["state_sha256"])
                or changed != {group for group in groups if prior_hashes.get(group) != state["groups"][group]}):
            raise ValueError("Stale staging release or incorrect staging group changes")
        if any(path.startswith(HISTORY.as_posix() + "/")
               and not path.startswith((HISTORY / state["release_id"]).as_posix() + "/") for path in paths):
            raise ValueError("Historical staging releases are immutable")
        for owner, refs, planned, image_name in (
            ("service", state["services"], state["selected_services"], None),
            ("migration", state["migrations"], state["selected_migrations"], "database-migrations"),
            ("check", {CHECKS: state["checks_image"]}, [CHECKS] if state["selected_checks"] else [], "deployment-checks"),
        ):
            if not set(planned) <= refs.keys() or (not previous and set(planned) != refs.keys()):
                raise ValueError(f"Invalid selected staging {owner} inventory")
            prior = {} if not previous else {
                "service": previous["services"], "migration": previous["migrations"], "check": {CHECKS: previous["checks_image"]},
            }[owner]
            if any(ref != (images[image_name or name]["reference"] if name in planned else prior[name]) for name, ref in refs.items()):
                raise ValueError(f"Unexpected staged {owner} image")

    identities = set()
    namespace = read_json(archive / "profile.json")["namespace"]
    for group in sorted(groups):
        files = read_group(live, group)
        if (group_hash(files) != state["groups"][group] or
                (group in changed and files != read_group(archive, group))):
            raise ValueError(f"Live staging bundle differs from the release for {group}")
        objects = list(yaml.safe_load_all(files["resources.yaml"]))
        workloads, jobs = [], []
        for obj in objects:
            kind, meta = obj["kind"], obj["metadata"]
            key = kind, meta["name"]
            if meta["namespace"] != namespace or key in identities:
                raise ValueError("Duplicate or cross-namespace staging ownership")
            identities.add(key)
            if kind in {"Deployment", "Rollout"}:
                workloads.append(obj)
            if kind == "Job":
                jobs.append(obj)
        if group in components:
            expected_jobs = [f"migration-{group}"] if group in migrations else []
            if ([item["metadata"]["name"] for item in workloads] != [group]
                    or [item["metadata"]["name"] for item in jobs] != expected_jobs):
                raise ValueError(f"Incorrect staging ownership for {group}")
            if workloads[0]["spec"]["template"]["spec"]["containers"][0]["image"] != state["services"][group]:
                raise ValueError(f"Incorrect staging workload image for {group}")
            for job in jobs:
                annotations = job["metadata"]["annotations"]
                if (annotations.get("argocd.argoproj.io/hook") != "Sync"
                        or annotations.get("argocd.argoproj.io/sync-wave") != "-10"
                        or job["spec"]["template"]["spec"]["containers"][0]["image"] != state["migrations"][group]):
                    raise ValueError(f"Incorrect staging migration for {group}")
        elif workloads or (group == SHARED and jobs):
            raise ValueError(f"Unexpected workload or Job in {group}")
        elif group == CHECKS:
            if (len(jobs) != 1 or jobs[0]["metadata"]["name"] != state["verification_job"]
                    or jobs[0]["metadata"]["annotations"].get("argocd.argoproj.io/hook") != "PostSync"
                    or jobs[0]["spec"]["template"]["spec"]["containers"][0]["image"] != state["checks_image"]):
                raise ValueError("Incorrect staging verification Job")

