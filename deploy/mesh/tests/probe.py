"""One read-only request from inside a caller pod; prints a machine-readable result."""
import json
import errno
import hashlib
import hmac
import os
import sys
import time
import urllib.error
import urllib.request
from urllib.parse import urlsplit

spec = json.loads(sys.argv[1])
started = time.monotonic()
if spec.get("protocol") == "grpc":
    import grpc
    sku = b"00000000-0000-0000-0000-000000000000"
    request = bytes([10, len(sku)]) + sku
    try:
        with grpc.insecure_channel(spec["target"]) as channel:
            response = channel.unary_unary("/ecommerce.product.v1.ProductService/GetSku")(
                request, metadata=(("x-service-identity", spec["identity"]),), timeout=30)
        print(json.dumps({"status": "OK", "body_hex": response.hex(),
                          "duration_ms": round((time.monotonic() - started) * 1000, 2)}))
    except grpc.RpcError as error:
        print(json.dumps({"status": error.code().name, "body": error.details(),
                          "connection_rejected": any(message in error.details().lower() for message in
                              ("connection reset", "connection refused", "socket closed", "connection closed")),
                          "duration_ms": round((time.monotonic() - started) * 1000, 2)}))
else:
    headers = {"X-Correlation-Id": "mesh-p1-verification", "X-Causation-Id": "mesh-p1-verification",
               **spec.get("headers", {})}
    if "identity" in spec:
        headers["X-Service-Identity"] = spec["identity"]
    if spec.get("sign"):
        timestamp = str(int(time.time()) + spec.get("signature_age_seconds", 0))
        path = urlsplit(spec["target"]).path
        payload = "\n".join((timestamp, spec.get("method", "GET"), path, spec.get("identity", "")))
        signature = hmac.new(os.environ["AUTH_SIGNING_KEY"].encode(), payload.encode(), hashlib.sha256).hexdigest()
        headers["X-Service-Signature"] = f"t={timestamp},v1={signature}"
    body = None
    if "body" in spec:
        body = json.dumps(spec["body"]).encode()
        headers["Content-Type"] = "application/json"
    request = urllib.request.Request(spec["target"], data=body, headers=headers, method=spec.get("method", "GET"))
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            raw = response.read()
            if spec.get("sensitive"):
                data = json.loads(raw)
                print(json.dumps({"status": response.status, "body_redacted": True,
                                  "cache_control": response.headers.get("Cache-Control"),
                                  "content_matches_fixture": data == spec.get("expected_content"),
                                  "duration_ms": round((time.monotonic() - started) * 1000, 2)}))
            else:
                print(json.dumps({"status": response.status, "body": raw.decode(errors="replace")[:2000]}))
    except urllib.error.HTTPError as error:
        raw = error.read()
        print(json.dumps({"status": error.code, **({"body_redacted": True} if spec.get("sensitive") else
                         {"body": raw.decode(errors="replace")[:2000]})}))
    except (urllib.error.URLError, TimeoutError, ConnectionError, OSError) as error:
        reason = getattr(error, "reason", error)
        if isinstance(reason, TimeoutError):
            status = "TIMEOUT"
        elif getattr(reason, "errno", None) in (errno.ECONNRESET, errno.ECONNREFUSED, errno.EPIPE):
            status = "CONNECTION_REJECTED"
        else:
            status = "TRANSPORT_ERROR"
        print(json.dumps({"status": status, "body": str(error)}))
