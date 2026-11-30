#!/usr/bin/env python3
"""Exercise the real local Auth -> Kafka -> Notification -> Auth -> Mailpit flow.

Creates one synthetic local account at example.invalid. Never prints or saves passwords,
OTP codes, reset URLs, email bodies, access tokens or request signatures.
"""
import argparse
import datetime as dt
import json
import re
import secrets
import time
import uuid
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

from local import ROOT, CONTEXT, guard, kube
from verify_live import request


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, default=ROOT / "docs/security/mesh-transport-evidence-2026-11-04")
    args = parser.parse_args()
    guard()
    # Refuse to exercise an externally delivering provider.
    deployment = json.loads(kube("-n", "ecommerce", "get", "deployment", "notification-service", "-o", "json", capture=True))
    env = {e["name"]: e.get("value") for e in deployment["spec"]["template"]["spec"]["containers"][0]["env"]}
    if env.get("NOTIFICATION_EMAIL_PROVIDER") != "smtp" or env.get("NOTIFICATION_EMAIL_SMTP_HOST") != "mailpit":
        raise RuntimeError("This test requires the local Mailpit SMTP sink")
    email = "mesh-transport-" + uuid.uuid4().hex[:12] + "@example.invalid"
    password = "Mesh!" + secrets.token_urlsafe(18) + "8a"
    results = []
    seen = set()

    def record(name, passed, **facts):
        results.append({"name": name, "passed": passed, **facts})
        print(f"{'PASS' if passed else 'FAIL'} {name}", flush=True)
        if not passed:
            raise RuntimeError(name + " failed (sensitive response omitted)")

    def post(path, body):
        return request("plain", {"target": "http://api-gateway.edge/api/v1/auth/" + path,
                                 "method": "POST", "body": body})

    def mailpit(path):
        return json.loads(kube("-n", "ecommerce", "exec", "deployment/mailpit", "--", "wget", "-qO-",
                               "http://127.0.0.1:8025/api/v1/" + path, capture=True))

    def next_mail():
        deadline = time.monotonic() + 60
        while time.monotonic() < deadline:
            messages = mailpit("search?query=to:" + email)["messages"]
            for message in messages:
                if message["ID"] not in seen:
                    seen.add(message["ID"])
                    return mailpit("message/" + message["ID"])
            time.sleep(2)
        raise RuntimeError("Timed out waiting for synthetic local email (body omitted)")

    try:
        result = post("registrations", {"email": email, "password": password, "confirm_password": password})
        record("real registration accepted", result["status"] == 202, status=result["status"])
        otp_message = next_mail()
        # Only the standalone code line; the footer's reference UUID may also contain six digits.
        codes = set(re.findall(r"(?m)^\s*(\d{6})\s*$", otp_message.get("Text", "")))
        record("real Notification worker delivers OTP to Mailpit", len(codes) == 1)
        result = post("email-verifications", {"email": email, "otp": next(iter(codes))})
        record("delivered OTP verifies synthetic account", result["status"] == 204, status=result["status"])
        result = post("password-reset-requests", {"email": email})
        record("real password reset accepted", result["status"] == 202, status=result["status"])
        reset_message = next_mail()
        urls = re.findall(r"https?://[^\s<>\"']+", reset_message.get("Text", ""))
        reset_tokens = [parse_qs(urlsplit(url).fragment).get("token", [""])[0] for url in urls]
        record("real Notification worker delivers reset token to Mailpit", any(len(t) >= 32 for t in reset_tokens))
    finally:
        args.output.mkdir(parents=True, exist_ok=True)
        report = {"timestamp": dt.datetime.now(dt.timezone.utc).isoformat(), "context": CONTEXT,
                  "scope": "Real local services and local Mailpit only; one synthetic account retained",
                  "email": email, "passed": sum(r["passed"] for r in results), "total": len(results), "results": results}
        (args.output / "notification-flow-results.json").write_text(json.dumps(report, indent=2), encoding="utf-8")


if __name__ == "__main__":
    main()
