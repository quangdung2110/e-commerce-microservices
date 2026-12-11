#!/usr/bin/env python3
"""Deliver an isolated kind rehearsal and emit evidence only after sandbox checks."""
import argparse
import json
import os
from pathlib import Path
import re
import time
from urllib.parse import urlencode, urlsplit

import yaml

from common import SHA, catalog, now, read_json, run, tree_sha, validate_manifest, verify_images, write_json
from delivery import download, github_run, gitops_environment
from e2e import RequestHTTPError, Scenario, request

GITOPS = "quangdung2110/e-commerce-microservices-gitops-rehearsal"
SOURCE = "quangdung2110/e-commerce-microservices"
BUNDLE = Path("rehearsal/kind-staging")
APP = "ecommerce-kind-staging"
WORKLOADS = {
    component: ("edge", "traefik" if component == "api-gateway" else component)
    if component in {"api-gateway", "frontend", "gateway-auth"}
    else ("ecommerce", component)
    for component in catalog()
}


def render(stack, target, images, revision, release):
    expected = {key: component for component, key in WORKLOADS.items()}
    deployments = {}
    for obj in yaml.safe_load_all(stack.read_text(encoding="utf-8")):
        if not obj or obj.get("kind") != "Deployment":
            continue
        meta = obj["metadata"]
        key = (meta.get("namespace"), meta["name"])
        if key not in expected:
            continue
        if key in deployments:
            raise ValueError("Duplicate rehearsal deployment")
        spec = obj["spec"]
        template = spec["template"]
        template["metadata"].setdefault("annotations", {})["delivery.ecommerce/rehearsal-release"] = release
        pod = template["spec"]
        if len(pod["containers"]) != 1:
            raise ValueError("Rehearsal expects one primary container per deployment")
        container = pod["containers"][0]
        container["image"] = images[expected[key]]["reference"]
        container["imagePullPolicy"] = "IfNotPresent"
        if key == ("ecommerce", "payment-service"):
            secret_refs = {
                env["name"]: env.get("valueFrom", {}).get("secretKeyRef", {}).get("name")
                for env in container["env"]
            }
            for name in ("PAYMENT_STRIPE_SECRET_KEY", "PAYMENT_STRIPE_PUBLISHABLE_KEY", "PAYMENT_STRIPE_WEBHOOK_SECRETS"):
                if secret_refs.get(name) != "stripe-sandbox-local":
                    raise ValueError("Payment must use the kind sandbox secret")
        for init in pod.get("initContainers", []):
            if init["image"].startswith("ecommerce-staging-local-"):
                if init["name"] != "notification-migrate" or key != ("ecommerce", "notification-service"):
                    raise ValueError("Unexpected local-only migration image in the rehearsal bundle")
                init["image"] = images["notification-service"]["reference"]
                init["imagePullPolicy"] = "IfNotPresent"
        spec["replicas"] = 1
        spec["strategy"] = {"type": "Recreate"}
        deployments[key] = obj
    if deployments.keys() != expected.keys():
        raise ValueError("Rehearsal is missing application deployments")
    target.mkdir(parents=True, exist_ok=True)
    if any(path.is_symlink() or path.name not in {"deployments.yaml", "kustomization.yaml"} for path in target.iterdir()):
        raise ValueError("Unexpected path in the staging-only bundle")
    (target / "deployments.yaml").write_text(
        yaml.safe_dump_all([deployments[key] for key in sorted(deployments)], sort_keys=False),
        encoding="utf-8", newline="\n",
    )
    (target / "kustomization.yaml").write_text(
        "apiVersion: kustomize.config.k8s.io/v1beta1\nkind: Kustomization\nresources: [deployments.yaml]\n",
        encoding="utf-8", newline="\n",
    )
    return {
        "proof_type": "kind-staging-rehearsal",
        "source_revision": revision,
        "release": release,
        "bundle_sha256": tree_sha(target),
        "images": {component: images[component]["reference"] for component in WORKLOADS},
    }


def check_gitops_checkout(gitops):
    remote = run(["git", "remote", "get-url", "origin"], cwd=gitops)
    if remote.rstrip("/").removesuffix(".git") != "https://github.com/" + GITOPS:
        raise ValueError("Checkout must target the isolated rehearsal repository")
    if (gitops / BUNDLE).resolve() != gitops.resolve() / BUNDLE:
        raise ValueError("Rehearsal bundle directory must not be a symlink")


def release_images(run_id, output):
    ci = github_run(SOURCE, run_id, ".github/workflows/ci.yml", ("push", "workflow_dispatch"))
    download(SOURCE, run_id, "release-manifest", output)
    manifest = read_json(output / "release-manifest.json")
    if manifest["revision"] != ci["head_sha"] or str(manifest["run_id"]) != run_id:
        raise ValueError("Release manifest is not bound to the requested CI run")
    images = validate_manifest(manifest, SOURCE)
    verify_images(images, SOURCE)
    return ci["head_sha"], images


def prepare(gitops, run_id, output):
    check_gitops_checkout(gitops)
    revision, images = release_images(run_id, output)
    source = output.resolve() / "source"
    run(["git", "worktree", "add", "--detach", str(source), revision])
    try:
        run(["python", "deploy/gitops/rehearsal/render-stack.py"], cwd=source)
        release = f"{revision[:12]}-{os.environ['GITHUB_RUN_ID']}-{os.environ['GITHUB_RUN_ATTEMPT']}"
        state = render(source / "deploy/gitops/rehearsal/stack/resources.yaml", gitops / BUNDLE, images, revision, release)
    finally:
        run(["git", "worktree", "remove", "--force", str(source)])
    env = gitops_environment()
    base = run(["git", "rev-parse", "HEAD"], cwd=gitops)
    run(["git", "config", "credential.helper", "!gh auth git-credential"], cwd=gitops)
    run(["git", "fetch", "origin", "main"], cwd=gitops, env=env)
    if run(["git", "rev-parse", "origin/main"], cwd=gitops) != base:
        raise ValueError("Rehearsal GitOps main moved while preparing the release")
    branch = f"codex/kind-staging-{release}"
    title = f"Rehearse staging {revision[:12]} on kind"
    run(["git", "switch", "-c", branch], cwd=gitops)
    run(["git", "add", "--", str(BUNDLE)], cwd=gitops)
    run(["git", "-c", "user.name=quangdung-ecommerce-gitops-cd[bot]",
         "-c", "user.email=delivery@users.noreply.github.com", "commit", "-m", title], cwd=gitops)
    head = run(["git", "rev-parse", "HEAD"], cwd=gitops)
    run(["git", "push", "origin", f"HEAD:{branch}"], cwd=gitops, env=env)
    url = run(["gh", "pr", "create", "--repo", GITOPS, "--base", "main", "--head", branch,
               "--title", title, "--body", "Deploy the digest-pinned application to the isolated kind rehearsal."], cwd=gitops, env=env)
    write_json(output / "candidate.json", {**state, "gitops_head": head, "pull_request": url})
    print(url, flush=True)
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as summary:
        summary.write(f"Review and merge the rehearsal PR: {url}\n")


def check_application(app):
    source = app.get("spec", {}).get("source", {})
    destination = app.get("spec", {}).get("destination", {})
    if (source.get("repoURL") not in {f"https://github.com/{GITOPS}.git", f"ssh://git@ssh.github.com:443/{GITOPS}.git"}
            or source.get("path") != BUNDLE.as_posix() or source.get("targetRevision") != "main"
            or destination.get("server") != "https://kubernetes.default.svc"
            or destination.get("namespace") != "ecommerce" or app["spec"].get("project") != APP):
        raise ValueError("Argo application is not bound to the rehearsal repository and destination")


def ready(app, managed, candidate, revision):
    check_application(app)
    status = app.get("status", {})
    sync = status.get("sync", {})
    operation = status.get("operationState", {})
    if sync.get("revision") != revision or operation.get("syncResult", {}).get("revision") != revision:
        return False
    if operation.get("phase") in {"Failed", "Error"}:
        raise RuntimeError("Argo CD rehearsal sync failed")
    if sync.get("status") != "Synced" or status.get("health", {}).get("status") != "Healthy" or operation.get("phase") != "Succeeded":
        return False
    deployments = {}
    for item in managed.get("items", []):
        if item["kind"] != "Deployment" or not item.get("liveState"):
            continue
        obj = item["liveState"]
        obj = json.loads(obj) if isinstance(obj, str) else obj
        deployments[(obj["metadata"]["namespace"], obj["metadata"]["name"])] = obj
    if deployments.keys() != set(WORKLOADS.values()):
        return False
    for component, key in WORKLOADS.items():
        obj = deployments[key]
        spec, live = obj["spec"], obj.get("status", {})
        template = spec["template"]
        if (template["metadata"].get("annotations", {}).get("delivery.ecommerce/rehearsal-release") != candidate["release"]
                or template["spec"]["containers"][0]["image"] != candidate["images"][component]
                or live.get("observedGeneration") != obj["metadata"]["generation"]
                or live.get("readyReplicas") != 1 or live.get("updatedReplicas") != 1):
            return False
    return True


def https_origin(name):
    origin = os.environ.get(name, "").rstrip("/")
    parsed = urlsplit(origin)
    if parsed.scheme != "https" or not parsed.hostname or parsed.username or parsed.path or parsed.query or parsed.fragment:
        raise ValueError(f"{name} must be an HTTPS origin")
    return origin


class ArgoUnavailable(RuntimeError):
    pass


def argo_get(suffix=""):
    origin = https_origin("REHEARSAL_ARGO_URL")
    endpoint = f"/api/v1/applications/{APP}{suffix}"
    project = urlencode({"project": APP})
    for delay in (2, 5, 10, None):
        try:
            return request("GET", f"{origin}{endpoint}?{project}",
                           token=os.environ["ARGOCD_AUTH_TOKEN"], timeout=30)
        except RequestHTTPError as error:
            if error.status not in {502, 503, 504}:
                raise RuntimeError(f"Argo CD GET {endpoint} returned HTTP {error.status}") from None
            reason = f"HTTP {error.status}"
        except OSError as error:
            reason = type(error).__name__
        message = f"Argo CD GET {endpoint} failed with {reason}"
        if delay is None:
            raise ArgoUnavailable(message)
        print(f"{message}; retrying in {delay}s", flush=True)
        time.sleep(delay)


def preflight(check_login=True):
    storefront = https_origin("REHEARSAL_STOREFRONT_URL")
    if storefront == https_origin("REHEARSAL_ARGO_URL"):
        raise ValueError("Use separate storefront and read-only Argo HTTPS origins")
    for name in ("ARGOCD_AUTH_TOKEN", "E2E_STRIPE_SECRET_KEY", "E2E_WEBHOOK_SECRET",
                 "E2E_EMAIL", "E2E_PASSWORD", "E2E_ADMIN_EMAIL", "E2E_ADMIN_PASSWORD",
                 "E2E_ADDRESS_ID", "E2E_SKU_ID"):
        if not os.environ.get(name):
            raise ValueError(f"Missing rehearsal setting: {name}")
    if not os.environ["E2E_WEBHOOK_SECRET"].startswith("whsec_"):
        raise ValueError("A rehearsal webhook signing secret is required")
    if os.environ["E2E_EMAIL"] == os.environ["E2E_ADMIN_EMAIL"]:
        raise ValueError("Use distinct rehearsal buyer and admin fixtures")
    scenario = Scenario({
        **os.environ,
        "DEPLOYMENT_ENVIRONMENT": "staging",
        "POD_NAMESPACE": "ecommerce",
        "E2E_ALLOWED_NAMESPACE": "ecommerce",
        "STOREFRONT_URL": storefront,
        "API_BASE_URL": storefront,
    })
    if scenario.stripe("GET", "balance").get("livemode") is not False:
        raise ValueError("Rehearsal requires a verified Stripe sandbox key")
    check_application(argo_get())
    if check_login:
        scenario.login()
    print("Rehearsal preflight passed", flush=True)


def merged_candidate(gitops, number, run_id, output):
    if not re.fullmatch(r"[1-9][0-9]*", number):
        raise ValueError("Invalid GitOps PR number")
    check_gitops_checkout(gitops)
    pr = json.loads(run(["gh", "api", f"repos/{GITOPS}/pulls/{number}"], env=gitops_environment()))
    revision = pr["merge_commit_sha"]
    if not pr["merged"] or pr["base"]["ref"] != "main" or not revision or not SHA.fullmatch(revision):
        raise ValueError("GitOps PR must already be merged to main")
    if revision != run(["git", "rev-parse", "HEAD"], cwd=gitops):
        raise ValueError(f"GitOps PR #{number} merge {revision} is no longer the checked-out main revision")

    source_revision, images = release_images(run_id, output)
    release = pr["head"]["ref"].removeprefix("codex/kind-staging-")
    if not re.fullmatch(rf"{source_revision[:12]}-[0-9]+-[0-9]+", release):
        raise ValueError("Merged GitOps PR does not belong to the requested source revision")
    bundle = gitops / BUNDLE
    objects = list(yaml.safe_load_all((bundle / "deployments.yaml").read_text(encoding="utf-8")))
    if len(objects) != len(WORKLOADS) or any(obj.get("kind") != "Deployment" for obj in objects):
        raise ValueError("Merged bundle must contain the rehearsal Deployments")
    expected_images = {component: images[component]["reference"] for component in WORKLOADS}
    expected = {key: (release, expected_images[component]) for component, key in WORKLOADS.items()}
    actual = {}
    for obj in objects:
        template = obj["spec"]["template"]
        meta = obj["metadata"]
        actual[(meta["namespace"], meta["name"])] = (
            template["metadata"].get("annotations", {}).get("delivery.ecommerce/rehearsal-release"),
            template["spec"]["containers"][0]["image"],
        )
    if actual != expected:
        raise ValueError("Merged rehearsal release markers or image digests differ from the candidate")
    print(f"Verifying existing GitOps PR #{number} at {revision} from CI run {run_id}", flush=True)
    return {
        "proof_type": "kind-staging-rehearsal",
        "source_revision": source_revision,
        "release": release,
        "bundle_sha256": tree_sha(bundle),
        "images": expected_images,
        "gitops_head": pr["head"]["sha"],
        "pull_request": f"https://github.com/{GITOPS}/pull/{number}",
    }, revision


def verify(gitops, candidate, output, revision=None):
    number = candidate["pull_request"].removeprefix(f"https://github.com/{GITOPS}/pull/")
    if not number.isdecimal() or not SHA.fullmatch(candidate["gitops_head"]):
        raise ValueError("Invalid rehearsal PR identity")
    env = gitops_environment()
    deadline = time.monotonic() + 1200
    while time.monotonic() < deadline:
        if revision is None:
            pr = json.loads(run(["gh", "api", f"repos/{GITOPS}/pulls/{number}"], env=env))
            if pr["head"]["sha"] != candidate["gitops_head"] or pr["base"]["ref"] != "main":
                raise ValueError("Rehearsal PR changed after preparation")
            if pr["state"] == "closed" and not pr["merged"]:
                raise ValueError("Rehearsal PR was closed without merging")
            if not pr["merged"]:
                time.sleep(10)
                continue
            revision = pr["merge_commit_sha"]
            if not SHA.fullmatch(revision):
                raise ValueError("Missing merge commit")
            run(["git", "fetch", "origin", "main"], cwd=gitops, env=env)
            run(["git", "switch", "--detach", revision], cwd=gitops)
            if tree_sha(gitops / BUNDLE) != candidate["bundle_sha256"]:
                raise ValueError("Merged rehearsal bundle differs from the prepared bundle")
        try:
            app = argo_get()
            managed = argo_get("/managed-resources")
        except ArgoUnavailable as error:
            print(f"{error}; continuing rollout checks", flush=True)
            time.sleep(10)
            continue
        if ready(app, managed, candidate, revision):
            print(f"Argo CD is Synced / Healthy at {revision}; warming up the rehearsal", flush=True)
            scenario = Scenario(cart_retry_delays=(1, 2), require_provider_webhook=True)
            if scenario.stripe("GET", "balance").get("livemode") is not False:
                raise ValueError("Rehearsal requires a verified Stripe sandbox key")
            scenario.warmup()
            print("Starting Stripe sandbox E2E", flush=True)
            scenario.run()
            # Ensure the observed release stayed in place during the mutating check.
            app = argo_get()
            managed = argo_get("/managed-resources")
            if not ready(app, managed, candidate, revision):
                raise RuntimeError("Rehearsal changed during sandbox verification")
            write_json(output, {**candidate, "gitops_revision": revision, "verified_at": now(),
                                "verification_run_id": os.environ["GITHUB_RUN_ID"], "sandbox_e2e": "passed"})
            return
        time.sleep(10)
    raise RuntimeError("Rehearsal PR and Argo application did not converge before timeout")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("preflight", "prepare", "verify"))
    parser.add_argument("--gitops", type=Path, default=Path("gitops-checkout"))
    parser.add_argument("--run-id")
    parser.add_argument("--gitops-pr")
    parser.add_argument("--output", type=Path, default=Path("ci-artifacts/kind-rehearsal"))
    args = parser.parse_args()
    if (os.environ.get("GITHUB_REPOSITORY") != SOURCE
            or os.environ.get("GITHUB_EVENT_NAME") != "workflow_dispatch"
            or os.environ.get("GITHUB_REF") != "refs/heads/main"):
        raise SystemExit("Use the manual rehearsal workflow in the canonical source repository")
    try:
        if args.action == "preflight":
            preflight(check_login=not args.gitops_pr)
        elif args.action == "prepare":
            prepare(args.gitops, args.run_id, args.output)
        else:
            if args.gitops_pr:
                candidate, revision = merged_candidate(args.gitops, args.gitops_pr, args.run_id, args.output)
            else:
                candidate = read_json(args.output / "candidate.json")
                revision = None
            verify(args.gitops, candidate, args.output / "staging-rehearsal-proof.json", revision)
    except Exception as error:
        raise SystemExit(f"Staging rehearsal failed: {type(error).__name__}: {error}") from None
