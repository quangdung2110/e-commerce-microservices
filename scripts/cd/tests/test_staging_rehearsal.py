import copy
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

import yaml

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from common import ROOT
from delivery import github_run
from rehearse_staging import APP, BUNDLE, GITOPS, SOURCE, WORKLOADS, ready, render


class StagingRehearsalTests(unittest.TestCase):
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
