"""Sensitive Auth content must not leave the in-pod verification process."""
import contextlib
import io
import json
import runpy
import unittest
import urllib.error
from pathlib import Path
from unittest.mock import patch

PROBE = Path(__file__).with_name("probe.py")


class Response:
    status = 200
    headers = {"Cache-Control": "no-store"}

    def __init__(self, raw):
        self.raw = raw

    def __enter__(self):
        return self

    def __exit__(self, *_):
        pass

    def read(self):
        return self.raw


class ProbePrivacyTests(unittest.TestCase):
    def test_timeout_is_not_evidence_of_plaintext_rejection(self):
        error = urllib.error.URLError(TimeoutError("timed out"))
        out = io.StringIO()
        with patch("sys.argv", [str(PROBE), json.dumps({"target": "http://auth.invalid"})]), patch("urllib.request.urlopen", side_effect=error), contextlib.redirect_stdout(out):
            runpy.run_path(str(PROBE), run_name="__main__")
        self.assertEqual("TIMEOUT", json.loads(out.getvalue())["status"])

    def test_success_compares_content_without_printing_secrets(self):
        payload = {"template_data": {"otp": "123456", "reset_url": "https://x.invalid/#token=SECRET"},
                   "recipient_email": "private@example.invalid"}
        spec = {"target": "http://auth.invalid/content", "sensitive": True, "expected_content": payload}
        out = io.StringIO()
        with patch("sys.argv", [str(PROBE), json.dumps(spec)]), patch("urllib.request.urlopen", return_value=Response(json.dumps(payload).encode())), contextlib.redirect_stdout(out):
            runpy.run_path(str(PROBE), run_name="__main__")
        result = json.loads(out.getvalue())
        self.assertTrue(result["content_matches_fixture"])
        self.assertEqual("no-store", result["cache_control"])
        for secret in ("123456", "SECRET", "private@example.invalid"):
            self.assertNotIn(secret, out.getvalue())

    def test_error_does_not_print_sensitive_body(self):
        error = urllib.error.HTTPError("http://auth.invalid", 401, "Unauthorized", {}, io.BytesIO(b"SECRET"))
        out = io.StringIO()
        with patch("sys.argv", [str(PROBE), json.dumps({"target": "http://auth.invalid", "sensitive": True})]), patch("urllib.request.urlopen", side_effect=error), contextlib.redirect_stdout(out):
            runpy.run_path(str(PROBE), run_name="__main__")
        self.assertEqual(401, json.loads(out.getvalue())["status"])
        self.assertNotIn("SECRET", out.getvalue())
