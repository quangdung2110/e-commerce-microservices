#!/usr/bin/env python3
"""Prove the gRPC per-try budget with a disposable 1.25s backend in the local mesh."""
import copy
import datetime as dt
import json
import time
from pathlib import Path

from local import ROOT, CONTEXT, apply, guard, kube
from verify_live import IMAGE, request


def main():
    guard()
    name = "mesh-grpc-budget-fixture"
    host = name + ".ecommerce.svc.cluster.local"
    server = '''import grpc,time
from concurrent.futures import ThreadPoolExecutor
def handle(data,context):
 time.sleep(1.25)
 sku=b"00000000-0000-0000-0000-000000000000"
 return bytes([18,38,10,36])+sku
server=grpc.server(ThreadPoolExecutor(max_workers=8))
server.add_generic_rpc_handlers((grpc.method_handlers_generic_handler("ecommerce.product.v1.ProductService",{"GetSku":grpc.unary_unary_rpc_method_handler(handle)}),))
server.add_insecure_port("[::]:9091");server.start();server.wait_for_termination()
'''
    deployment = {"apiVersion": "v1", "kind": "Pod", "metadata": {"name": name, "namespace": "ecommerce",
        "labels": {"app.kubernetes.io/name": name}}, "spec": {"serviceAccountName": "product-service",
        "automountServiceAccountToken": False, "containers": [{"name": "server", "image": IMAGE,
        "imagePullPolicy": "Never", "command": ["python", "-u", "-c", server],
        "readinessProbe": {"tcpSocket": {"port": 9091}, "periodSeconds": 1},
        "resources": {"requests": {"cpu": "10m", "memory": "32Mi"}, "limits": {"memory": "128Mi"}}}]}}
    service = {"apiVersion": "v1", "kind": "Service", "metadata": {"name": name, "namespace": "ecommerce"},
               "spec": {"selector": {"app.kubernetes.io/name": name},
                        "ports": [{"name": "grpc", "port": 9091, "appProtocol": "grpc"}]}}
    policy = {"apiVersion": "security.istio.io/v1", "kind": "AuthorizationPolicy", "metadata": {"name": name, "namespace": "ecommerce"},
              "spec": {"targetRefs": [{"group": "", "kind": "Service", "name": name}], "action": "ALLOW",
                       "rules": [{"from": [{"source": {"principals": ["cluster.local/ns/ecommerce/sa/checkout-service"]}}],
                                  "to": [{"operation": {"ports": ["9091"], "methods": ["POST"],
                                      "paths": ["/ecommerce.product.v1.ProductService/GetSku"]}}]}]}}
    vs = json.loads(kube("-n", "ecommerce", "get", "virtualservice", "product-service", "-o", "json", capture=True))
    route = copy.deepcopy(next(r for r in vs["spec"]["http"] if r["name"] == "product-grpc"))
    route["route"][0]["destination"]["host"] = host
    vs = {"apiVersion": "networking.istio.io/v1", "kind": "VirtualService", "metadata": {"name": name, "namespace": "ecommerce"},
          "spec": {"hosts": [host], "http": [route]}}
    results = []
    try:
        route["retries"]["perTryTimeout"] = "1s"
        apply([deployment, service, policy, vs])
        kube("-n", "ecommerce", "wait", "--for=condition=Ready", "pod/" + name, "--timeout=60s")
        time.sleep(3)
        for budget in (1, 2):
            if budget == 2:
                route["retries"]["perTryTimeout"] = "2s"
                apply([vs])
                time.sleep(3)
            for i in range(3):
                r = request("checkout", {"protocol": "grpc", "target": host + ":9091", "identity": "checkout-service"})
                expected = "UNAVAILABLE" if budget == 1 else "OK"
                passed = r["status"] == expected and (budget != 1 or "timeout" in r.get("body", "").lower())
                results.append({"per_try_timeout_s": budget, "backend_delay_s": 1.25, "response": r, "passed": passed})
                print(f"{'PASS' if passed else 'FAIL'} budget {budget}s / backend 1.25s: {r['status']}", flush=True)
    finally:
        for resource in ("virtualservice", "authorizationpolicy", "service", "pod"):
            kube("-n", "ecommerce", "delete", resource, name, "--ignore-not-found", "--wait=false", capture=True)
        out = ROOT / "docs/security/mesh-transport-evidence-2026-11-04"
        out.mkdir(parents=True, exist_ok=True)
        report = {"timestamp": dt.datetime.now(dt.timezone.utc).isoformat(), "context": CONTEXT,
                  "passed": sum(r["passed"] for r in results), "total": len(results), "results": results}
        (out / "grpc-budget-results.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
    if len(results) != 6 or not all(r["passed"] for r in results):
        raise SystemExit(1)


if __name__ == "__main__":
    main()
