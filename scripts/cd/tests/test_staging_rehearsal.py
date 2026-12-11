import copy
from io import BytesIO
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch
from urllib.error import HTTPError

import yaml

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from common import ROOT
from delivery import github_run
from e2e import RequestHTTPError, Scenario
from rehearse_staging import APP, BUNDLE, GITOPS, SOURCE, WORKLOADS, argo_get, merged_candidate, ready, render


sys.path.insert(0, str(ROOT / "deploy/gitops/rehearsal"))
from kind_preflight import connector_sources, validate_health_checks


class StagingRehearsalTests(unittest.TestCase):
    def test_bootstrap_agrees_with_mesh_and_rejects_wrong_cdc_database(self):
        stack = ROOT / "deploy/gitops/rehearsal/stack/resources.yaml"
        objects = list(yaml.safe_load_all(stack.read_text(encoding="utf-8")))
        topology = yaml.safe_load((ROOT / "deploy/mesh/topology.yaml").read_text(encoding="utf-8"))
        validate_health_checks(objects, topology)
        self.assertEqual(connector_sources(objects)["payment-outbox-connector"],
                         ("postgres-ops", 5432, "payment_service"))
        config = next(obj for obj in objects if "payment-outbox.json" in obj.get("data", {}))
        original = config["data"]["payment-outbox.json"]
        config["data"]["payment-outbox.json"] = original.replace("${DB_HOSTNAME:postgres-ops}", "postgres")
        with self.assertRaisesRegex(ValueError, "payment-outbox-connector.*different PostgreSQL"):
            connector_sources(objects)

    def test_production_promotion_rejects_rehearsal_workflow_run(self):
        rehearsal_run = {
            "conclusion": "success",
            "status": "completed",
            "head_branch": "main",
            "event": "workflow_dispatch",
            "path": ".github/workflows/cd-staging-rehearsal.yml",
            "repository": {"full_name": SOURCE},
        }
        with patch("delivery.run", return_value=json.dumps(rehearsal_run)):
            with self.assertRaisesRegex(ValueError, "successful trusted main-branch run"):
                github_run(SOURCE, "123", ".github/workflows/cd-staging.yml", ("workflow_run", "workflow_dispatch"))

    @patch.dict("os.environ", {"REHEARSAL_ARGO_URL": "https://argo.example", "ARGOCD_AUTH_TOKEN": "test"})
    @patch("rehearse_staging.time.sleep")
    @patch("e2e.urllib.request.build_opener")
    def test_retries_argo_html_502_but_fails_on_403(self, opener, sleep):
        response = opener.return_value.open.return_value.__enter__.return_value
        response.status = 200
        response.read.return_value = b'{"items": []}'
        opener.return_value.open.side_effect = [
            HTTPError("https://argo.example", 502, "Bad Gateway", None, BytesIO(b"<h1>Bad Gateway</h1>")),
            opener.return_value.open.return_value,
            HTTPError("https://argo.example", 403, "Forbidden", None, BytesIO()),
        ]
        self.assertEqual(argo_get("/managed-resources"), {"items": []})
        with self.assertRaisesRegex(RuntimeError, f"{APP}/managed-resources returned HTTP 403"):
            argo_get("/managed-resources")
        sleep.assert_called_once_with(2)

    @patch("e2e.time.sleep")
    def test_cart_add_retry_reuses_key_and_does_not_repeat_checkout(self, sleep):
        scenario = Scenario({
            "DEPLOYMENT_ENVIRONMENT": "staging",
            "POD_NAMESPACE": "ecommerce",
            "E2E_ALLOWED_NAMESPACE": "ecommerce",
            "API_BASE_URL": "https://rehearsal.example",
            "STOREFRONT_URL": "https://rehearsal.example",
            "E2E_STRIPE_SECRET_KEY": "sk_test_fixture",
            "E2E_SKU_ID": "fixture-sku",
            "E2E_ADDRESS_ID": "fixture-address",
        }, cart_retry_delays=(1, 2))
        submission = {"order_id": "123"}
        scenario.api = Mock(side_effect=[RequestHTTPError(503), {}, {"checkout_token": "token"}, submission, {}])

        self.assertEqual(scenario.create_order(), ("123", submission))

        calls = scenario.api.call_args_list
        self.assertEqual(calls[0], calls[1])
        self.assertEqual([call.args[1] for call in calls], [
            "/api/v1/carts/mine/items", "/api/v1/carts/mine/items",
            "/api/v1/checkout/preview", "/api/v1/checkout/submit", "/api/v1/carts/mine/items",
        ])
        sleep.assert_called_once_with(1)

    def test_rehearsal_waits_for_stripe_delivery_before_replaying(self):
        scenario = Scenario({
            "DEPLOYMENT_ENVIRONMENT": "staging",
            "POD_NAMESPACE": "ecommerce",
            "E2E_ALLOWED_NAMESPACE": "ecommerce",
            "API_BASE_URL": "https://rehearsal.example",
            "STOREFRONT_URL": "https://rehearsal.example",
            "E2E_STRIPE_SECRET_KEY": "sk_test_fixture",
        }, require_provider_webhook=True)
        calls = Mock()
        scenario.login = calls.login
        scenario.create_order = calls.create_order
        calls.create_order.side_effect = [("123", {}), ("124", {
            "payment": {"client_secret": "pi_fixture_secret_value"},
        })]
        scenario.stripe = calls.stripe
        calls.stripe.return_value = {"livemode": False}
        scenario.api = calls.api
        scenario.poll = calls.poll
        calls.poll.return_value = {"payment": {"active_attempt_number": 1}}
        scenario.replay_webhook = calls.replay_webhook

        scenario.run()

        confirm, first_poll, replay, second_poll = calls.mock_calls[6:10]
        self.assertEqual(confirm.args[:2], ("POST", "payment_intents/pi_fixture/confirm"))
        self.assertEqual(first_poll[0], "poll")
        self.assertEqual(first_poll.args[0], "124")
        self.assertFalse(first_poll.args[1]({"payment_status": "PENDING"}))
        self.assertTrue(first_poll.args[1]({"payment_status": "PAID"}))
        self.assertEqual(replay.args, ("pi_fixture",))
        self.assertEqual(second_poll.args[0], "124")

    @patch("e2e.time.sleep")
    def test_warmup_retries_preview_and_clears_only_fixture_without_submitting(self, sleep):
        scenario = Scenario({
            "DEPLOYMENT_ENVIRONMENT": "staging",
            "POD_NAMESPACE": "ecommerce",
            "E2E_ALLOWED_NAMESPACE": "ecommerce",
            "API_BASE_URL": "https://rehearsal.example",
            "STOREFRONT_URL": "https://rehearsal.example",
            "E2E_STRIPE_SECRET_KEY": "sk_test_fixture",
            "E2E_SKU_ID": "fixture-sku",
            "E2E_ADDRESS_ID": "fixture-address",
        })
        scenario.login = Mock()
        scenario.stripe = Mock()
        scenario.api = Mock(side_effect=[{}, RequestHTTPError(503), {"checkout_token": "token"}, {}, {"items": []}])

        scenario.warmup()

        calls = scenario.api.call_args_list
        self.assertEqual(calls[1], calls[2])
        self.assertEqual([(call.args[0], call.args[1]) for call in calls], [
            ("POST", "/api/v1/carts/mine/items"),
            ("POST", "/api/v1/checkout/preview"),
            ("POST", "/api/v1/checkout/preview"),
            ("DELETE", "/api/v1/carts/mine/items"),
            ("GET", "/api/v1/carts/mine"),
        ])
        self.assertEqual(calls[3].args[2], {"sku_ids": ["fixture-sku"]})
        scenario.stripe.assert_not_called()
        sleep.assert_called_once_with(1)
        scenario.api.reset_mock(side_effect=True)
        scenario.api.side_effect = [{}, RequestHTTPError(403), {}]
        with self.assertRaises(RequestHTTPError):
            scenario.warmup()
        self.assertEqual(scenario.api.call_args.args[:2], ("DELETE", "/api/v1/carts/mine/items"))

    @patch("e2e.time.sleep")
    def test_order_status_poll_continues_after_gateway_502(self, sleep):
        scenario = Scenario({
            "DEPLOYMENT_ENVIRONMENT": "staging",
            "POD_NAMESPACE": "ecommerce",
            "E2E_ALLOWED_NAMESPACE": "ecommerce",
            "API_BASE_URL": "https://rehearsal.example",
            "STOREFRONT_URL": "https://rehearsal.example",
            "E2E_STRIPE_SECRET_KEY": "sk_test_fixture",
        })
        scenario.api = Mock(side_effect=[RequestHTTPError(502), {"payment_status": "PAID"}])

        self.assertEqual(scenario.poll("123", lambda order: order["payment_status"] == "PAID"),
                         {"payment_status": "PAID"})

        self.assertEqual(scenario.api.call_args_list[0], scenario.api.call_args_list[1])
        self.assertEqual(scenario.api.call_args.args, ("GET", "/api/v1/orders/123"))
        sleep.assert_called_once_with(2)

    def test_existing_candidate_uses_merged_release_and_rejects_different_digests(self):
        source, revision, head = "a" * 40, "b" * 40, "c" * 40
        release = f"{source[:12]}-123-1"
        images = {name: {"reference": f"ghcr.io/test/{name}@sha256:{'a' * 64}"} for name in WORKLOADS}
        pr = {
            "merged": True, "merge_commit_sha": revision, "base": {"ref": "main"},
            "head": {"sha": head, "ref": f"codex/kind-staging-{release}"},
        }
        with tempfile.TemporaryDirectory() as tmp:
            gitops = Path(tmp)
            expected = render(ROOT / "deploy/gitops/rehearsal/stack/resources.yaml",
                              gitops / BUNDLE, images, source, release)
            with (patch("rehearse_staging.run") as run,
                  patch("rehearse_staging.gitops_environment"),
                  patch("rehearse_staging.release_images", return_value=(source, images))):
                reads = [f"https://github.com/{GITOPS}.git", json.dumps(pr), revision]
                run.side_effect = reads
                candidate, actual_revision = merged_candidate(gitops, "8", "42", gitops / "output")
                self.assertEqual(actual_revision, revision)
                self.assertEqual(candidate, {**expected, "gitops_head": head,
                                             "pull_request": f"https://github.com/{GITOPS}/pull/8"})
                self.assertEqual([call.args[0][:2] for call in run.call_args_list],
                                 [["git", "remote"], ["gh", "api"], ["git", "rev-parse"]])
                run.side_effect = reads
                images["frontend"]["reference"] = "old:latest"
                with self.assertRaisesRegex(ValueError, "image digests differ"):
                    merged_candidate(gitops, "8", "42", gitops / "output")

    def test_only_kind_workloads_and_digest_pinned_replicas_can_pass(self):
        stack = ROOT / "deploy/gitops/rehearsal/stack/resources.yaml"
        images = {name: {"reference": f"ghcr.io/test/{name}@sha256:{'a' * 64}"} for name in WORKLOADS}
        with tempfile.TemporaryDirectory() as tmp:
            output = Path(tmp) / BUNDLE
            proof = render(stack, output, images, "a" * 40, "rehearsal-1")
            objects = list(yaml.safe_load_all((output / "deployments.yaml").read_text(encoding="utf-8")))
        self.assertEqual(len(objects), len(WORKLOADS))
        self.assertEqual(proof["proof_type"], "kind-staging-rehearsal")
        self.assertNotIn("production_bundle_sha256", proof)
        for obj in objects:
            self.assertEqual(obj["kind"], "Deployment")
            self.assertEqual(obj["spec"]["replicas"], 1)
            obj["metadata"]["generation"] = 1
            obj["status"] = {"observedGeneration": 1, "readyReplicas": 1, "updatedReplicas": 1}
        revision = "b" * 40
        managed = {"items": [{"kind": "Deployment", "liveState": obj} for obj in objects]}
        app = {
            "spec": {
                "source": {"repoURL": f"https://github.com/{GITOPS}.git", "path": BUNDLE.as_posix(), "targetRevision": "main"},
                "destination": {"server": "https://kubernetes.default.svc", "namespace": "ecommerce"},
                "project": APP,
            },
            "status": {
                "sync": {"revision": revision, "status": "Synced"}, "health": {"status": "Healthy"},
                "operationState": {"phase": "Succeeded", "syncResult": {"revision": revision}},
            },
        }
        self.assertTrue(ready(app, managed, proof, revision))
        self.assertFalse(ready(app, managed, proof, "c" * 40))
        stale = copy.deepcopy(managed)
        stale["items"][0]["liveState"]["status"]["observedGeneration"] = 0
        self.assertFalse(ready(app, stale, proof, revision))
        stale = copy.deepcopy(managed)
        stale["items"][0]["liveState"]["spec"]["template"]["spec"]["containers"][0]["image"] = "old:latest"
        self.assertFalse(ready(app, stale, proof, revision))
        app["spec"]["destination"]["namespace"] = "ecommerce-production"
        with self.assertRaisesRegex(ValueError, "rehearsal repository and destination"):
            ready(app, managed, proof, revision)


if __name__ == "__main__":
    unittest.main()
