"""Compare Headlamp's live API proxy with the owning cluster; never print tokens/logs."""
import datetime as dt
import json
from pathlib import Path
import urllib.error
import urllib.request

from local import kube, run, STATE

BASE = "http://127.0.0.1:4466"
PROXY = BASE + "/clusters/kind-ecommerce-mesh"
checks = []


def request(path, body=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(PROXY + path, data=data,
                                 headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=30) as response:
        return response.status, response.read()


def check(name, passed, **details):
    checks.append({"name": name, "passed": bool(passed), **details})
    print(f"{'PASS' if passed else 'FAIL'} {name}")


with urllib.request.urlopen(BASE, timeout=20) as response:
    check("Headlamp HTML responds", response.status == 200)
with urllib.request.urlopen(BASE + "/config", timeout=20) as response:
    config = json.load(response)
    check("Only isolated mesh context exposed", [c["name"] for c in config["clusters"]] == ["kind-ecommerce-mesh"])

snapshot = {}
for resource in ["nodes", "pods", "namespaces"]:
    direct = json.loads(kube("get", resource, "-A", "-o", "json"))["items"]
    status, raw = request("/api/v1/" + resource)
    proxied = json.loads(raw)["items"]
    expected = {x["metadata"]["uid"] for x in direct}
    actual = {x["metadata"]["uid"] for x in proxied}
    check(f"{resource}: Headlamp matches cluster", status == 200 and actual == expected,
          clusterCount=len(expected), headlampCount=len(actual))
    snapshot[resource] = proxied

for resource in ["nodes", "pods"]:
    status, raw = request("/apis/metrics.k8s.io/v1beta1/" + resource)
    metrics = json.loads(raw)["items"]
    check(f"CPU/RAM metrics for {resource}", status == 200 and len(metrics) > 0,
          count=len(metrics), samples=[{"name": x["metadata"]["name"],
              "timestamp": x.get("timestamp"), "usage": x.get("usage")} for x in metrics] if resource == "nodes" else [])

pod = next(x for x in snapshot["pods"] if x["metadata"]["namespace"] == "ecommerce"
           and x["metadata"]["name"].startswith("product-service-"))
path = f"/api/v1/namespaces/ecommerce/pods/{pod['metadata']['name']}/log?tailLines=1"
status, raw = request(path)
check("Pod logs readable", status == 200, bytesRead=len(raw))
status, raw = request("/api/v1/nodes?watch=true&timeoutSeconds=2")
check("Live watch readable", status == 200 and b'"type"' in raw, bytesRead=len(raw))

for label, attributes, expected in [
    ("read nodes allowed", {"verb": "list", "resource": "nodes", "group": ""}, True),
    ("read secrets denied", {"verb": "list", "resource": "secrets", "group": ""}, False),
    ("create pods denied", {"verb": "create", "resource": "pods", "group": "", "namespace": "ecommerce"}, False),
    ("delete deployment denied", {"verb": "delete", "resource": "deployments", "group": "apps", "namespace": "ecommerce"}, False),
    ("exec denied", {"verb": "create", "resource": "pods", "subresource": "exec", "group": "", "namespace": "ecommerce"}, False),
]:
    status, raw = request("/apis/authorization.k8s.io/v1/selfsubjectaccessreviews", {
        "apiVersion": "authorization.k8s.io/v1", "kind": "SelfSubjectAccessReview",
        "spec": {"resourceAttributes": attributes}})
    allowed = json.loads(raw)["status"]["allowed"]
    check(label, allowed is expected)
try:
    request("/api/v1/secrets?limit=1")
    check("Actual secrets endpoint forbidden", False)
except urllib.error.HTTPError as error:
    check("Actual secrets endpoint forbidden", error.code == 403, status=error.code)

inspect = json.loads(run("docker", "inspect", "ecommerce-headlamp"))[0]
bindings = inspect["NetworkSettings"]["Ports"]["4466/tcp"]
check("UI published only on Windows loopback", bindings == [{"HostIp": "127.0.0.1", "HostPort": "4466"}])
check("Kubeconfig mounted read-only", all(not m["RW"] for m in inspect["Mounts"]))

not_ready = [{"namespace": p["metadata"]["namespace"], "name": p["metadata"]["name"],
              "phase": p["status"].get("phase"),
              "containers": [{"name": c["name"], "ready": c.get("ready"),
                              "restarts": c.get("restartCount"), "state": c.get("state")}
                             for c in p["status"].get("containerStatuses", [])]}
             for p in snapshot["pods"] if not any(c["type"] == "Ready" and c["status"] == "True"
                 for c in p["status"].get("conditions", []))]
result = {"checkedAt": dt.datetime.now(dt.timezone.utc).isoformat(), "checks": checks,
          "nodes": [{"name": n["metadata"]["name"], "conditions": n["status"]["conditions"]} for n in snapshot["nodes"]],
          "pods": {"total": len(snapshot["pods"]), "notReady": not_ready},
          "credentialSession": json.loads((STATE / "session.json").read_text())}
(STATE / "verification.json").write_text(json.dumps(result, indent=2))
print(json.dumps({"passed": sum(c["passed"] for c in checks), "total": len(checks), "pods": result["pods"]}, indent=2))
raise SystemExit(0 if all(c["passed"] for c in checks) else 1)
