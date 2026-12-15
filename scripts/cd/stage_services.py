"""Prepare staging-only GitOps releases from a verified complete CI image snapshot."""
import json
import re
import sys

from common import ROOT, SHA, catalog, read_json, run, sha, validate_manifest, write_json
from render import external_secret, migration_job, render_environment, validate_config, workload
from staging_layout import CHECKS, HISTORY, LIVE, SHARED, STATE, bundle_text, group_hash, load_state, state_hash, write_group


def scope_changes(root, paths):
    # Reuse the CI dependency rules without the full-snapshot expansion used for image publication.
    sys.path.insert(0, str(ROOT / "scripts/ci"))
    from plan import plan
    selected = {item["name"] for item in plan(root, paths)["images"]["include"]}
    components = catalog()
    owners = {name for name, component in components.items() if component.get("migration")}
    if any(path.startswith("deploy/migrations/") for path in paths):
        migrations = owners
    else:
        migrations = {name for name in owners if any(
            path.startswith(f"java/services/{name}/src/main/resources/db/migration/")
            or path.startswith(f"go/services/{name}/migrations/") for path in paths)}
    return selected & components.keys(), migrations, "deployment-checks" in selected


def source_changes(previous, revision):
    run(["git", "merge-base", "--is-ancestor", previous["source_revision"], revision], cwd=ROOT)
    return run(["git", "diff", "--no-renames", "--name-only", "-z", previous["source_revision"], revision], cwd=ROOT).split("\0")


def grouped_resources(config, state):
    profile = config["environments"]["staging"]
    components = catalog()
    images = {name: {"reference": image} for name, image in state["services"].items()}
    images.update({"deployment-checks": {"reference": state["checks_image"]},
                   "database-migrations": {"reference": next(iter(state["migrations"].values()))}})
    _, rendered = render_environment(config, "staging", images, state["release_id"], state["source_revision"],
                                     state["configuration_revision"], state["source_run_id"], [])
    groups = {}
    owned = set()
    for name, component in components.items():
        image = state["services"][name]
        # This hash belongs to the service template, never the environment release ID.
        original = workload(name, component, image, profile, "staging-workload")
        local_hash = sha(original)
        objects = workload(name, component, image, profile, local_hash)
        owned.update((obj["kind"], obj["metadata"]["name"]) for obj in original
                     if name != "api-gateway" or obj["kind"] != "ConfigMap")
        if component["runtime_properties"]:
            secret = external_secret(name, {key: key for key in component["runtime_properties"]}, profile)
            objects.append(secret)
            owned.add((secret["kind"], secret["metadata"]["name"]))
        if component.get("migration"):
            migrator = migration_job(name, component, state["migrations"][name], profile, local_hash)
            # Argo ignores hook-only diffs. A runner-only change must make the
            # Application OutOfSync without changing its Pod template.
            controller, = [obj for obj in objects if obj["kind"] in {"Deployment", "Rollout"}]
            controller["metadata"]["annotations"]["delivery.ecommerce/migration-digest"] = state["migrations"][name].split("@", 1)[-1]
            if name == "review-service":
                migrator[1]["spec"]["template"]["spec"]["containers"][0]["env"] += [
                    {"name": key, "value": "review"} for key in ("FLYWAY_DEFAULT_SCHEMA", "FLYWAY_SCHEMAS")]
            objects.extend(migrator)
            owned.update((obj["kind"], obj["metadata"]["name"]) for obj in migrator)
        groups[name] = objects

    groups[SHARED], groups[CHECKS] = [], []
    for obj in rendered:
        kind, name = obj["kind"], obj["metadata"]["name"]
        if (kind, name) in owned or (kind == "ConfigMap" and name.startswith("gateway-config-")):
            continue
        is_check = (kind == "Job" or (kind == "ConfigMap" and name.startswith("deployment-checks-"))
                    or (kind == "ExternalSecret" and name.startswith("checks-e2e-")))
        groups[CHECKS if is_check else SHARED].append(obj)
    # The checks Application is synced explicitly at the merged Git revision.
    # Keep its manifests stable for a service-only release.
    config_map, = [obj for obj in groups[CHECKS] if obj["kind"] == "ConfigMap"]
    job, = [obj for obj in groups[CHECKS] if obj["kind"] == "Job"]
    parameters = json.loads(config_map["data"]["checks.json"])
    del parameters["state_sha256"]
    checks_hash = sha({"checks": parameters, "probes": config_map["data"]["provider-probes.yaml"],
                       "image": state["checks_image"]})
    config_map["metadata"]["name"] = "deployment-checks-" + checks_hash[:10]
    config_map["data"]["checks.json"] = json.dumps({**parameters, "state_sha256": checks_hash})
    job["metadata"]["name"] = "verify-" + checks_hash[:16]
    volume, = [volume for volume in job["spec"]["template"]["spec"]["volumes"] if volume["name"] == "checks"]
    volume["configMap"]["name"] = config_map["metadata"]["name"]
    return groups


def prepare_services(config, manifest, gitops, release_id, configuration_revision, paths=None):
    validate_config(config, activation=True)
    images = validate_manifest(manifest, config["source_repository"])
    if not SHA.fullmatch(configuration_revision) or not re.fullmatch(r"[a-z0-9-]{1,90}", release_id):
        raise ValueError("Invalid staging release identity")
    archive = gitops / HISTORY / release_id
    if archive.exists():
        raise ValueError("Staging release already exists")
    previous = load_state(gitops)
    legacy = gitops / "environments/staging/state.json"
    if not previous and legacy.exists():
        # An archived monolithic state still protects against staging an older source commit.
        run(["git", "merge-base", "--is-ancestor", read_json(legacy)["source_revision"], manifest["revision"]], cwd=ROOT)
    components = catalog()
    owners = {name for name, component in components.items() if component.get("migration")}
    if previous:
        selected, migrations, checks = scope_changes(ROOT, source_changes(previous, manifest["revision"]) if paths is None else paths)
    else:
        selected, migrations, checks = set(components), owners, True
    state = {
        "schema_version": 1, "release_id": release_id, "source_revision": manifest["revision"],
        "source_run_id": str(manifest["run_id"]), "configuration_revision": configuration_revision,
        "profile_sha256": sha(config["environments"]["staging"]),
        "previous_state": previous and previous["state_sha256"],
        "selected_services": sorted(selected), "selected_migrations": sorted(migrations), "selected_checks": checks,
        "services": {name: images[name]["reference"] if name in selected else previous["services"][name] for name in components},
        "migrations": {name: images["database-migrations"]["reference"] if name in migrations else previous["migrations"][name]
                       for name in sorted(owners)},
        "checks_image": images["deployment-checks"]["reference"] if checks else previous["checks_image"],
    }
    resources = grouped_resources(config, state)
    state["verification_job"], = [obj["metadata"]["name"] for obj in resources[CHECKS] if obj["kind"] == "Job"]
    state["groups"] = {name: group_hash(bundle_text(objects)) for name, objects in resources.items()}
    prior_hashes = previous["groups"] if previous else {}
    state["changed_groups"] = sorted(name for name, digest in state["groups"].items() if prior_hashes.get(name) != digest)
    state["state_sha256"] = state_hash(state)
    for name in state["changed_groups"]:
        write_group(archive, name, resources[name])
        write_group(gitops / LIVE, name, resources[name])
    write_json(archive / "manifest.json", manifest)
    write_json(archive / "profile.json", config["environments"]["staging"])
    write_json(archive / STATE, state)
    write_json(gitops / LIVE / STATE, state)
    return state

