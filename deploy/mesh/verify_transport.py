#!/usr/bin/env python3
"""Local-only HTTP/gRPC and Auth content transport checks. Never persist response secrets."""
from __future__ import annotations

import argparse
import datetime as dt
import json
import secrets
import uuid
from pathlib import Path

from local import ROOT, CONFIG, CONTEXT, apply, guard, kube, run, tool
from verify_live import CALLERS, IMAGE, request


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, default=ROOT / "docs/security/mesh-transport-evidence-2026-11-04")
    parser.add_argument("--grpc-count", type=int, default=30)
    args = parser.parse_args()
    guard()
    args.output.mkdir(parents=True, exist_ok=True)
    results = []
    created_keys = []
    probe_name = "mesh-probe-notification"
    CALLERS["notification"] = ("ecommerce", "notification-service")

    def check(name, caller, spec, statuses, validate=lambda r: True):
        result = request(caller, spec)
        passed = result["status"] in statuses and validate(result)
        # Intentionally exclude request specs, signatures, bodies and fixture values from evidence.
        safe = {k: v for k, v in result.items() if k in (
            "status", "duration_ms", "body_redacted", "cache_control", "content_matches_fixture", "connection_rejected")}
        results.append({"name": name, "caller": caller, "response": safe, "passed": passed})
        print(f"{'PASS' if passed else 'FAIL'} {name}: {result['status']}", flush=True)
        return result

    def pod_ip(service):
        pods = json.loads(kube("-n", "ecommerce", "get", "pods", "-l", f"app.kubernetes.io/name={service}",
                               "-o", "json", capture=True))["items"]
        return next(p["status"]["podIP"] for p in pods if p["status"]["phase"] == "Running")

    deployment = json.loads(kube("-n", "ecommerce", "get", "deployment", "notification-service", "-o", "json", capture=True))
    env = deployment["spec"]["template"]["spec"]["containers"][0]["env"]
    key_env = next(e for e in env if e["name"] == "NOTIFICATION_AUTH_SIGNING_KEY")
    key_env = {**key_env, "name": "AUTH_SIGNING_KEY"}
    apply([{"apiVersion": "v1", "kind": "Pod", "metadata": {"name": probe_name, "namespace": "ecommerce",
        "labels": {"app.kubernetes.io/name": probe_name, "mesh.ecommerce/test": "transport"}}, "spec": {
        "serviceAccountName": "notification-service", "automountServiceAccountToken": False,
        "containers": [{"name": "probe", "image": IMAGE, "imagePullPolicy": "Never", "env": [key_env],
                        "securityContext": {"allowPrivilegeEscalation": False, "capabilities": {"drop": ["ALL"]}},
                        "resources": {"requests": {"cpu": "10m", "memory": "32Mi"}, "limits": {"memory": "128Mi"}}}]}}])
    kube("-n", "ecommerce", "wait", "--for=condition=Ready", "pod/" + probe_name, "--timeout=60s")
    auth_ip = pod_ip("auth-service")
    product_ip = pod_ip("product-service")
    base = "http://auth-service.ecommerce.svc.cluster.local:8081"
    try:
        for kind in ("otp", "reset_url"):
            delivery_id = str(uuid.uuid4())
            expiry = (dt.datetime.now(dt.timezone.utc) + dt.timedelta(minutes=10)).strftime("%Y-%m-%dT%H:%M:%SZ")
            content = {"delivery_id": delivery_id, "recipient_email": "mesh-transport-fixture@example.invalid",
                       "template": "REGISTRATION_VERIFICATION" if kind == "otp" else "PASSWORD_RESET",
                       "expires_at": expiry, "template_data": {kind: str(secrets.randbelow(900000) + 100000) if kind == "otp" else
                           "https://example.invalid/reset#token=" + secrets.token_urlsafe(24)}}
            key = "auth:delivery:" + delivery_id
            created_keys.append(key)
            # Only synthetic delivery content; no OTP challenge or redeemable reset token is created.
            seeded = kube("-n", "data", "exec", "-i", "redis-0", "--", "redis-cli", "-x", "EVAL",
                          'return redis.call("SET", KEYS[1], ARGV[1], "EX", 600)', "1", key,
                          input=json.dumps({**content, "account_id": str(uuid.uuid4())}), capture=True)
            if seeded.strip() != "OK":
                raise RuntimeError("Could not seed synthetic Auth delivery")
            path = f"/internal/v1/auth/notification-deliveries/{delivery_id}/content"
            spec = {"target": base + path, "method": "POST", "identity": "notification-service", "sensitive": True}
            check(kind + " authorized content", "notification", {**spec, "sign": True, "expected_content": content}, [200],
                  lambda r: r.get("content_matches_fixture") is True and r.get("cache_control") == "no-store")
            check(kind + " missing HMAC", "notification", spec, [401])
            check(kind + " expired HMAC", "notification", {**spec, "sign": True, "signature_age_seconds": -3600}, [401])
            check(kind + " forged caller over Service DNS", "checkout", spec, [403])
            direct = {**spec, "target": f"http://{auth_ip}:8081" + path}
            check(kind + " authorized principal Pod IP bypass", "notification", {**direct, "sign": True}, [403])
            check(kind + " forged caller Pod IP bypass", "checkout", direct, [403])
            for target_type, target in (("Service DNS", base + path), ("Pod IP", direct["target"])):
                check(kind + " plaintext " + target_type, "inbound-plain", {**spec, "target": target}, ["CONNECTION_REJECTED"])

        grpc = {"protocol": "grpc", "target": "product-service.ecommerce.svc.cluster.local:9091", "identity": "checkout-service"}
        for i in range(args.grpc_count):
            check(f"gRPC authorized fresh channel {i + 1}", "checkout", grpc, ["OK"])
        check("gRPC wrong principal forged header", "order", grpc, ["PERMISSION_DENIED"])
        check("gRPC direct Pod IP", "checkout", {**grpc, "target": f"{product_ip}:9091"}, ["PERMISSION_DENIED"])
        check("gRPC plaintext Service DNS", "inbound-plain", grpc, ["UNAVAILABLE"], lambda r: r.get("connection_rejected") is True)
        check("gRPC plaintext Pod IP", "inbound-plain", {**grpc, "target": f"{product_ip}:9091"}, ["UNAVAILABLE"],
              lambda r: r.get("connection_rejected") is True)
    finally:
        for key in created_keys:
            kube("-n", "data", "exec", "redis-0", "--", "redis-cli", "DEL", key, capture=True)
        kube("-n", "ecommerce", "delete", "pod", probe_name, "--wait=false", capture=True)
        report = {"timestamp": dt.datetime.now(dt.timezone.utc).isoformat(), "context": CONTEXT,
                  "scope": "Local mesh only; synthetic Auth content, no redeemable credential, response bodies redacted",
                  "passed": sum(r["passed"] for r in results), "total": len(results), "results": results}
        (args.output / "transport-results.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
    for resource in ("workloads", "certificates"):
        output = run([tool("istioctl"), "--kubeconfig", CONFIG, "ztunnel-config", resource,
                      "--node", "ecommerce-mesh-worker"], capture=True)
        (args.output / f"ztunnel-{resource}.txt").write_text(output, encoding="utf-8")
    print(f"{report['passed']}/{report['total']} transport checks passed", flush=True)
    if report["passed"] != report["total"]:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
