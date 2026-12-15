"""Publish a scoped release to the dedicated private kind staging GitOps repository."""
import argparse
from pathlib import Path
import runpy
import sys
import tempfile

import yaml

from common import ROOT, SHA, DIGEST, catalog, expected_images, read_json, run, verify_images, write_json
from delivery import download, github_run, open_pr
from rehearse_staging import GITOPS, SOURCE, WORKLOADS, check_gitops_checkout
from service_staging_pilot import REHEARSAL, bundles, fit_rehearsal_node
from stage_services import scope_changes, source_changes
from staging_layout import LIVE, STATE, group_path, load_state, state_hash, write_group

BOT = "quangdung-ecommerce-gitops-cd[bot]"
SSH_URL = "ssh://git@ssh.github.com:443/" + GITOPS + ".git"


def verified_ci(run_id, output):
    ci = github_run(SOURCE, run_id, ".github/workflows/ci.yml", ("push", "workflow_dispatch"))
    download(SOURCE, run_id, "release-manifest", output)
    manifest = read_json(output / "release-manifest.json")
    revision = ci["head_sha"]
    if (not SHA.fullmatch(revision) or manifest["schema_version"] != 1 or manifest["repository"] != SOURCE
            or manifest["revision"] != revision or str(manifest["run_id"]) != str(run_id)):
        raise ValueError("The release manifest does not match the verified main CI run")
    records = {}
    for item in manifest["images"]:
        name = item["name"]
        expected = "ghcr.io/" + SOURCE.lower() + "/" + name
        digest = item["digest"]
        if (name in records or name not in expected_images() | {"minio"} or not DIGEST.fullmatch(digest)
                or digest == "sha256:" + "0" * 64 or item["image"] != expected
                or item["reference"] != expected + "@" + digest or item["revision"] != revision
                or str(item["run_id"]) != str(run_id)):
            raise ValueError("Invalid or unbound image in CI release manifest")
        records[name] = item
    return revision, records


def prepare(gitops, revision, run_id, records, paths=None):
    check_gitops_checkout(gitops)
    live = gitops / LIVE
    if live.resolve() != gitops.resolve() / LIVE:
        raise ValueError("The staging deployment directory cannot be a symlink")
    previous = load_state(gitops)
    components = set(WORKLOADS)
    owners = {name for name, component in catalog().items() if component.get("migration")}
    if previous:
        if previous["state_sha256"] != state_hash(previous) or previous["environment"] != "kind-staging":
            raise ValueError("The kind staging baseline is invalid")
        selected, migrations, _ = scope_changes(ROOT, source_changes(previous, revision) if paths is None else paths)
    else:
        selected, migrations = components, owners
    wanted = selected | ({"database-migrations"} if migrations else set())
    if not wanted <= records.keys():
        raise ValueError("CI is missing a digest for a change since the last staging release; publish a complete main snapshot")
    verify_images({name: records[name] for name in wanted}, SOURCE)
    services = {name: records[name]["reference"] if name in selected else previous["services"][name] for name in components}
    runners = {name: records["database-migrations"]["reference"] if name in migrations else previous["migrations"][name] for name in owners}
    changed = {name for name in components if not previous or services[name] != previous["services"][name]
               or runners.get(name) != previous["migrations"].get(name)}
    if not changed:
        return None

    images = {name: {"reference": ref} for name, ref in services.items()}
    images["database-migrations"] = {"reference": next(iter(runners.values()))}
    sys.path.insert(0, str(REHEARSAL))
    public, _ = runpy.run_path(str(REHEARSAL / "render-stack.py"))["render"]()
    fit_rehearsal_node(public)
    with tempfile.TemporaryDirectory(prefix="official-kind-staging-") as name:
        generated, _ = bundles(public, Path(name), images, revision)
        for component in sorted(changed):
            path = generated / LIVE / group_path(component) / "resources.yaml"
            objects = list(yaml.safe_load_all(path.read_text(encoding="utf-8")))
            for obj in objects:
                if obj["kind"] not in {"Deployment", "Job"}:
                    continue
                pod = obj["spec"]["template"]["spec"]
                pod.pop("imagePullSecrets", None)
                if obj["kind"] == "Job":
                    pod["containers"][0]["image"] = runners[component]
            deployment, = [obj for obj in objects if obj["kind"] == "Deployment"]
            if component in runners:
                deployment["metadata"].setdefault("annotations", {})["delivery.ecommerce/migration-digest"] = runners[component].split("@")[1]
            if previous and services[component] == previous["services"][component]:
                old_path = live / group_path(component) / "resources.yaml"
                old, = [obj for obj in yaml.safe_load_all(old_path.read_text(encoding="utf-8")) if obj["kind"] == "Deployment"]
                deployment["spec"]["template"] = old["spec"]["template"]
            write_group(live, component, objects)

    state = {
        "schema_version": 1, "environment": "kind-staging", "source_ci_run": str(run_id), "source_revision": revision,
        "services": services, "migrations": runners, "changed_services": sorted(changed),
        "previous_state_sha256": previous and previous["state_sha256"],
    }
    state["state_sha256"] = state_hash(state)
    write_json(live / STATE, state)
    return state


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--gitops", required=True, type=Path)
    parser.add_argument("--run-id", required=True)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    revision, records = verified_ci(args.run_id, args.output)
    state = prepare(args.gitops, revision, args.run_id, records)
    if not state:
        print("No workload or migration runner digest changed since the last kind staging release")
        return
    release = revision[:12] + "-" + args.run_id
    services = state["changed_services"]
    scope = ", ".join(services) if len(services) <= 3 else f"{len(services)} services"
    url = open_pr({"gitops_repository": GITOPS, "gitops_bot_login": BOT}, args.gitops,
                  "codex/kind-service-release-" + release, f"Stage {scope} from {release}",
                  "Verified source CI run " + str(args.run_id) + ".\n\nChanged services: " + ", ".join(services) + ".\n",
                  paths=(LIVE.as_posix(),))
    write_json(args.output / "kind-staging-candidate.json", {"pull_request": url, "state": state})
    print(url, flush=True)


if __name__ == "__main__":
    main()
