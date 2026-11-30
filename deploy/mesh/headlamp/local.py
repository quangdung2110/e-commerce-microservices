"""Local read-only Headlamp container for the existing ecommerce-mesh kind cluster.

Uses Docker exec for bootstrap; does not change Windows' kubeconfig/context.
Credentials live only in ignored .tools/mesh/headlamp. Requires Python + PyYAML.
"""
from __future__ import annotations

import argparse
import base64
import datetime as dt
import hashlib
import json
from pathlib import Path
import subprocess
import urllib.request

import yaml

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
STATE = ROOT / ".tools/mesh/headlamp"
AUTH = STATE / "auth"
NODE = "ecommerce-mesh-control-plane"
CONTEXT = "kind-ecommerce-mesh"


def run(*args, input=None):
    result = subprocess.run([str(x) for x in args], input=input, text=True,
                            encoding="utf-8", capture_output=True, cwd=ROOT)
    if result.returncode:
        # Do not include stdin or stdout, which can contain credentials.
        raise RuntimeError(f"{args[0]} failed: {result.stderr[:2000]}")
    return result.stdout


def kube(*args, input=None):
    return run("docker", "exec", "-i", NODE, "kubectl",
               "--kubeconfig=/etc/kubernetes/admin.conf", "--request-timeout=20s",
               *args, input=input)


def apply(docs):
    result = kube("apply", "-f", "-", input=yaml.safe_dump_all(docs, sort_keys=False))
    print(result.strip())


def start():
    nodes = json.loads(kube("get", "nodes", "-o", "json"))["items"]
    if {n["metadata"]["name"] for n in nodes} != {NODE, "ecommerce-mesh-worker"}:
        raise RuntimeError("Expected the existing two-node ecommerce-mesh cluster")
    AUTH.mkdir(parents=True, exist_ok=True)
    apply(list(yaml.safe_load_all((HERE / "rbac.yaml").read_text())))
    token = kube("-n", "kube-system", "create", "token", "headlamp-viewer", "--duration=24h").strip()
    (AUTH / "token").write_text(token, encoding="utf-8")
    ca = run("docker", "exec", NODE, "cat", "/etc/kubernetes/pki/ca.crt")
    config = {
        "apiVersion": "v1", "kind": "Config", "current-context": CONTEXT,
        "clusters": [{"name": CONTEXT, "cluster": {
            "server": f"https://{NODE}:6443",
            "certificate-authority-data": base64.b64encode(ca.encode()).decode()}}],
        "contexts": [{"name": CONTEXT, "context": {"cluster": CONTEXT, "user": "headlamp-viewer"}}],
        "users": [{"name": "headlamp-viewer", "user": {"tokenFile": "/headlamp/config/token"}}],
    }
    (AUTH / "kubeconfig").write_text(yaml.safe_dump(config), encoding="utf-8")
    claims = json.loads(base64.urlsafe_b64decode(token.split(".")[1] + "=="))
    expiry = dt.datetime.fromtimestamp(claims["exp"], dt.timezone.utc).isoformat()
    (STATE / "session.json").write_text(json.dumps({"expiresAt": expiry}, indent=2))
    print(run("docker", "compose", "-f", HERE / "compose.yaml", "up", "-d", "--force-recreate").strip())
    print(f"Headlamp: http://localhost:4466 ; read-only credentials expire {expiry}")


def metrics():
    """Install pinned Metrics Server, verifying kubelet and aggregation TLS."""
    STATE.mkdir(parents=True, exist_ok=True)
    url = "https://github.com/kubernetes-sigs/metrics-server/releases/download/v0.9.1/components.yaml"
    raw = urllib.request.urlopen(url, timeout=60).read()
    expected = "3c7f57cdbee0f57fb0259a150e8f6d6cb4f29d72d1aa5dce8803151dd6d4c2a1"
    if hashlib.sha256(raw).hexdigest() != expected:
        raise RuntimeError("Pinned Metrics Server manifest checksum mismatch")
    (STATE / "metrics-server-upstream.yaml").write_bytes(raw)
    print("Metrics Server v0.9.1 manifest SHA256:", hashlib.sha256(raw).hexdigest())
    docs = list(yaml.safe_load_all(raw))
    nodes = json.loads(kube("get", "nodes", "-o", "json"))["items"]
    bundle = ""
    aliases = []
    for node in nodes:
        name = node["metadata"]["name"]
        # Each kind kubelet file includes its serving cert AND its self-signed CA.
        bundle += run("docker", "exec", name, "cat", "/var/lib/kubelet/pki/kubelet.crt") + "\n"
        ip = next(a["address"] for a in node["status"]["addresses"] if a["type"] == "InternalIP")
        aliases.append({"ip": ip, "hostnames": [name]})
    apply([{"apiVersion": "v1", "kind": "ConfigMap", "metadata": {
        "name": "metrics-server-kubelet-ca", "namespace": "kube-system"}, "data": {"ca.crt": bundle}}])
    # Private key stays in this ignored local directory and a Kubernetes TLS Secret.
    cert_file = STATE / "metrics-server.crt"
    key_file = STATE / "metrics-server.key"
    if not cert_file.exists() or not key_file.exists():
        run("docker", "exec", NODE, "mkdir", "-p", "/tmp/ecommerce-headlamp-metrics")
        run("docker", "exec", NODE, "openssl", "req", "-x509", "-newkey", "rsa:2048",
            "-sha256", "-nodes", "-days", "365", "-subj", "/CN=metrics-server.kube-system.svc",
            "-addext", "subjectAltName=DNS:metrics-server,DNS:metrics-server.kube-system,DNS:metrics-server.kube-system.svc,DNS:metrics-server.kube-system.svc.cluster.local",
            "-keyout", "/tmp/ecommerce-headlamp-metrics/server.key", "-out", "/tmp/ecommerce-headlamp-metrics/server.crt")
        cert_file.write_text(run("docker", "exec", NODE, "cat", "/tmp/ecommerce-headlamp-metrics/server.crt"))
        key_file.write_text(run("docker", "exec", NODE, "cat", "/tmp/ecommerce-headlamp-metrics/server.key"))
        run("docker", "exec", NODE, "rm", "--", "/tmp/ecommerce-headlamp-metrics/server.key", "/tmp/ecommerce-headlamp-metrics/server.crt")
    cert = cert_file.read_bytes()
    apply([{"apiVersion": "v1", "kind": "Secret", "type": "kubernetes.io/tls", "metadata": {
        "name": "metrics-server-serving", "namespace": "kube-system"}, "data": {
            "tls.crt": base64.b64encode(cert).decode(), "tls.key": base64.b64encode(key_file.read_bytes()).decode()}}])
    for doc in docs:
        if doc["kind"] == "Deployment":
            pod = doc["spec"]["template"]["spec"]
            pod["hostAliases"] = aliases
            container = pod["containers"][0]
            container["args"] = [a for a in container["args"] if not a.startswith("--kubelet-preferred-address-types=")]
            container["args"] += ["--kubelet-preferred-address-types=Hostname",
                                  "--kubelet-certificate-authority=/etc/kubelet-ca/ca.crt",
                                  "--tls-cert-file=/etc/serving/tls.crt", "--tls-private-key-file=/etc/serving/tls.key"]
            container["volumeMounts"] += [
                {"name": "kubelet-ca", "mountPath": "/etc/kubelet-ca", "readOnly": True},
                {"name": "serving", "mountPath": "/etc/serving", "readOnly": True}]
            pod["volumes"] += [
                {"name": "kubelet-ca", "configMap": {"name": "metrics-server-kubelet-ca"}},
                {"name": "serving", "secret": {"secretName": "metrics-server-serving"}}]
            container["resources"]["limits"] = {"memory": "400Mi"}
        elif doc["kind"] == "APIService":
            doc["spec"].pop("insecureSkipTLSVerify", None)
            doc["spec"]["caBundle"] = base64.b64encode(cert).decode()
    (STATE / "metrics-server-rendered.yaml").write_text(yaml.safe_dump_all(
        [d for d in docs if d["kind"] != "Secret"], sort_keys=False))
    apply(docs)
    print("Metrics Server installed; allow about a minute for first samples.")


def check():
    print(run("docker", "inspect", "ecommerce-headlamp", "--format", "{{.State.Status}} {{json .NetworkSettings.Ports}}"))
    print(kube("get", "nodes"))
    print(kube("top", "nodes"))
    print(kube("get", "pods", "-A"))
    print("Credential expiry:", (STATE / "session.json").read_text())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["start", "metrics", "check", "stop"])
    action = parser.parse_args().action
    if action == "stop":
        print(run("docker", "compose", "-f", HERE / "compose.yaml", "stop"))
    else:
        globals()[action]()
