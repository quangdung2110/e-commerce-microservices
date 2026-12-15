import io
import json
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import yaml

from test_delivery import configuration, manifest
from common import catalog, read_json
from delivery import bootstrap
from stage_services import prepare_services
from staging_layout import CHECKS, LIVE, STATE, app_name, group_path, read_group
from validate_gitops import validate
from verify_service_staging import sync_checks


class ServiceStagingTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.repo = Path(temporary.name) / "gitops"
        self.config = configuration()
        bootstrap(self.config, self.repo)
        self.git("init", "-q", "-b", "main")
        self.git("config", "user.name", "Test")
        self.git("config", "user.email", "test@example.invalid")
        self.commit("GitOps bootstrap")

    def git(self, *args):
        return subprocess.check_output(["git", "-C", self.repo, *args], text=True).strip()

    def commit(self, message):
        self.git("add", ".")
        self.git("commit", "-qm", message)
        return self.git("rev-parse", "HEAD")

    def render(self, revision, paths=None):
        return prepare_services(self.config, manifest(revision * 40), self.repo, "stage-" + revision, "b" * 40, paths)

    def test_full_ci_snapshot_only_changes_order_in_gitops(self):
        bootstrap_revision = self.git("rev-parse", "HEAD")
        first = self.render("a")
        baseline = self.commit("Initial staging deployment")
        validate(self.repo, bootstrap_revision, self.config["gitops_bot_login"])
        self.assertEqual(set(first["changed_groups"]), set(catalog()) | {"shared", CHECKS})
        self.git("switch", "-c", "staging-order")
        second = self.render("c", ["java/services/order-service/src/main/java/OrderServiceApplication.java"])
        candidate = self.commit("Update only Order")
        validate(self.repo, baseline, self.config["gitops_bot_login"])
        self.git("switch", "main")
        self.git("merge", "--no-ff", "-qm", "Merge staging candidate", candidate)
        self.assertEqual(second["changed_groups"], ["order-service"])
        self.assertEqual(second["selected_services"], ["order-service"])
        self.assertEqual(first["migrations"], second["migrations"])
        for name in set(catalog()) - {"order-service"}:
            self.assertEqual(first["services"][name], second["services"][name])
            self.assertEqual(first["groups"][name], second["groups"][name])
        paths = set(self.git("diff", "--name-only", baseline, "HEAD").splitlines())
        workload_changes = {p for p in paths if p.startswith((LIVE / "services").as_posix())}
        self.assertEqual(workload_changes, {(LIVE / group_path("order-service") / "resources.yaml").as_posix()})
        self.assertFalse(any("production" in path or "/checks/" in path or "/shared/" in path for path in paths))
        self.assertEqual(read_json(self.repo / LIVE / STATE), second)

    def test_runner_only_release_marks_the_affected_app_out_of_sync_without_restarting_pods(self):
        first = self.render("a")
        baseline = self.commit("Initial staging deployment")
        def orders():
            return list(yaml.safe_load_all(read_group(self.repo / LIVE, "order-service")["resources.yaml"]))
        before = next(obj for obj in orders() if obj["kind"] == "Deployment")
        updated = self.render("c", ["deploy/migrations/run.sh"])
        after = next(obj for obj in orders() if obj["kind"] == "Deployment")
        self.assertEqual(before["spec"]["template"], after["spec"]["template"])
        self.assertNotEqual(before["metadata"]["annotations"], after["metadata"]["annotations"])
        self.assertEqual(first["services"], updated["services"])
        self.assertEqual(set(updated["changed_groups"]), set(updated["migrations"]))
        self.commit("Publish migration runner update")
        validate(self.repo, baseline, self.config["gitops_bot_login"])

    def test_staging_gate_rejects_peer_edits_and_legacy_changes(self):
        self.render("a")
        baseline = self.commit("Initial staging deployment")
        self.render("c", ["go/services/cart-service/cmd/server/main.go"])
        cart = read_group(self.repo / LIVE, "cart-service")
        self.assertNotIn("kind: Job", cart["resources.yaml"])
        order = self.repo / LIVE / group_path("order-service") / "resources.yaml"
        order.write_text(order.read_text(encoding="utf-8") + "\n# unrelated peer edit\n", encoding="utf-8")
        self.commit("Unexpected peer edit")
        with self.assertRaisesRegex(ValueError, "Live staging bundle differs"):
            validate(self.repo, baseline, self.config["gitops_bot_login"])
        (self.repo / "environments/staging/state.json").write_text("{}", encoding="utf-8")
        self.commit("Unexpected legacy staging write")
        with self.assertRaisesRegex(ValueError, "legacy staging"):
            validate(self.repo, baseline, self.config["gitops_bot_login"])

    def test_staging_checks_use_the_tracking_branch_without_revision_override(self):
        revision = "a" * 40
        response = {"operation": {"sync": {"revision": revision}}}
        with patch("verify_service_staging.urllib.request.urlopen",
                   return_value=io.BytesIO(json.dumps(response).encode())) as send:
            sync_checks("https://argocd.example.invalid", "token", revision)
        request = send.call_args.args[0]
        self.assertTrue(request.full_url.endswith("/ecommerce-staging-checks/sync"))
        self.assertNotIn("revision", json.loads(request.data))
        with patch("verify_service_staging.urllib.request.urlopen",
                   return_value=io.BytesIO(json.dumps(response).encode())):
            with self.assertRaisesRegex(RuntimeError, "unexpected GitOps revision"):
                sync_checks("https://argocd.example.invalid", "token", "b" * 40)

    def test_bootstrap_has_one_owner_per_service_and_manual_staging_checks(self):
        def apps(environment):
            path = self.repo / "bootstrap" / environment / "argocd.yaml"
            return {item["metadata"]["name"]: item for item in yaml.safe_load_all(path.read_text(encoding="utf-8"))
                    if item["kind"] == "Application"}
        staging = apps("staging")
        self.assertEqual(set(staging), {app_name(name) for name in catalog()} |
                         {app_name("shared"), app_name("checks"), "ecommerce-staging-mesh"})
        self.assertNotIn("automated", staging[app_name(CHECKS)]["spec"]["syncPolicy"])
        for name in catalog():
            spec = staging[app_name(name)]["spec"]
            self.assertEqual(spec["source"]["path"], (LIVE / group_path(name)).as_posix())
            self.assertIn("automated", spec["syncPolicy"])
        self.assertEqual(set(apps("production")), {"ecommerce-production", "ecommerce-production-mesh"})

