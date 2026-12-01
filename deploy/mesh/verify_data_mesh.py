#!/usr/bin/env python3
"""Verify declared TCP access to real data listeners on the isolated ambient kind cluster."""

import argparse
from concurrent.futures import ThreadPoolExecutor
import json
from pathlib import Path
import socket
import ssl
import struct
import sys
from uuid import uuid4


LISTENERS = {
    ("postgres", 5432): ("postgres", 5432, "postgres"),
    ("postgres", 9188): ("postgres-volume-metrics", 9188, "http"),
    ("redis", 6379): ("redis", 6379, "redis"),
    ("checkout-redis", 6379): ("checkout-redis", 6379, "tls"),
    ("kafka", 9092): ("kafka", 9092, "kafka"),
    ("kafka-connect", 8443): ("kafka-connect", 8083, "tls"),
    ("kafka-connect", 9405): ("cdc-monitor", 9405, "http"),
    ("zookeeper", 2181): ("zookeeper", 2181, "zookeeper"),
    ("elasticsearch", 9200): ("elasticsearch", 9200, "tls"),
    ("minio", 9000): ("minio", 9000, "http"),
    ("temporal", 7233): ("temporal", 7233, "grpc"),
}

REQUESTS = {
    "postgres": struct.pack("!II", 8, 80877103),  # PostgreSQL SSLRequest.
    "redis": b"*1\r\n$4\r\nPING\r\n",
    "kafka": struct.pack("!IhhIh", 10, 18, 0, 1234, -1),  # Kafka ApiVersions v0.
    "zookeeper": b"ruok",
    "http": b"GET /metrics HTTP/1.0\r\n\r\n",
    "grpc": b"PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n" + b"\0\0\0\4\0\0\0\0\0",
}


def reachable(host, port, protocol, timeout):
    try:
        with socket.create_connection((host, port), timeout=timeout) as connection:
            if protocol == "tls":
                try:
                    with ssl.create_default_context().wrap_socket(connection, server_hostname=host):
                        return True
                except ssl.SSLCertVerificationError:
                    # The private peer certificate proves the listener replied. The separate
                    # data-security suite verifies trust and application credentials.
                    return True
            connection.sendall(REQUESTS[protocol])
            with connection.makefile("rb") as stream:
                response = stream.read({"postgres": 1, "kafka": 8, "grpc": 9}.get(protocol, 4))
            if protocol == "postgres":
                return response in (b"S", b"N")
            if protocol == "kafka":
                return len(response) == 8 and struct.unpack("!II", response)[1] == 1234
            if protocol == "grpc":
                return len(response) == 9 and response[3] == 4
            if protocol == "redis":
                return response in (b"+PON", b"-NOA")
            if protocol == "http":
                return response == b"HTTP"
            return bool(response)
    except OSError:
        return False


def main():
    import yaml
    from local import MESH, apply, guard, kube

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    guard()
    topology = yaml.safe_load((MESH / "topology.yaml").read_text(encoding="utf-8"))
    matrix = {(name, port): callers for name, listeners in topology["data_access"].items()
              for port, callers in listeners.items()}
    if set(matrix) != set(LISTENERS):
        raise RuntimeError("Wire probes must cover every configured data listener")
    pods = json.loads(kube("-n", "data", "get", "pods", "-o", "json", capture=True))["items"]
    pod_ips = {p["metadata"]["labels"].get("app"): p["status"]["podIP"] for p in pods
               if p["status"].get("podIP")
               and any(c["type"] == "Ready" and c["status"] == "True" for c in p["status"].get("conditions", []))}
    if missing := sorted({target for target, _ in matrix} - pod_ips.keys()):
        raise RuntimeError("Data workloads must be ready before testing: " + ", ".join(missing))

    run_id = uuid4().hex[:8]
    probes = {}
    cases = []

    def probe(identity, advertised=None, mesh=True):
        key = (identity, advertised, mesh)
        if key not in probes:
            namespace, account = identity.split("/")
            labels = {"mesh.ecommerce/data-test": run_id}
            if advertised:
                labels["app.kubernetes.io/name"] = advertised
            if not mesh:
                labels["istio.io/dataplane-mode"] = "none"
            probes[key] = {"apiVersion": "v1", "kind": "Pod",
                           "metadata": {"name": f"data-test-{run_id}-{len(probes)}", "namespace": namespace,
                                        "labels": labels},
                           "spec": {"serviceAccountName": account, "automountServiceAccountToken": False,
                                    "restartPolicy": "Never",
                                    "readinessGates": [{"conditionType": "security.ecommerce/traffic-disabled"}],
                                    "nodeSelector": {"kubernetes.io/hostname": "ecommerce-mesh-control-plane"},
                                    "tolerations": [{"key": "node-role.kubernetes.io/control-plane", "effect": "NoSchedule"}],
                                    "containers": [{"name": "probe", "image": "ecommerce-mesh-probe:local",
                                                    "imagePullPolicy": "Never", "command": ["sleep", "600"]}]}}
        return probes[key]

    for (destination, port), callers in matrix.items():
        service, service_port, protocol = LISTENERS[destination, port]
        address = f"{service}.data.svc.cluster.local"
        for identity in callers:
            namespace, account = identity.split("/")
            cases.append((identity, probe(identity, account if namespace == "ecommerce" else None),
                          address, service_port, protocol, True))
        # Use a client label that passes the Kubernetes egress selector but retain the default identity.
        namespace, account = callers[0].split("/")
        advertised = account if namespace == "ecommerce" else None
        wrong_identity = probe(f"{namespace}/default", advertised)
        outside_mesh = probe(callers[0], advertised, mesh=False)
        targets = ((address, service_port), (pod_ips[destination], port))
        for target, target_port in targets:
            cases.append(("wrong-identity", wrong_identity, target, target_port, protocol, False))
            cases.append(("outside-mesh", outside_mesh, target, target_port, protocol, False))
        for other_port, other_callers in topology["data_access"][destination].items():
            if other_port != port:
                for identity in sorted(set(other_callers) - set(callers))[:1]:
                    namespace, account = identity.split("/")
                    other_listener = probe(identity, account if namespace == "ecommerce" else None)
                    for target, target_port in targets:
                        cases.append(("wrong-listener", other_listener, target, target_port, protocol, False))

    pod_code = Path(__file__).read_text(encoding="utf-8")

    def check(case):
        identity, pod, address, port, protocol, expected = case
        metadata = pod["metadata"]
        # Execute in probe mode without writing credentials or native protocol responses to logs.
        timeout = "15" if expected else "3"
        for attempt in range(1, 3 if expected else 2):
            wire = kube("-n", metadata["namespace"], "exec", "-i", metadata["name"], "--",
                        "python", "-", "--wire", address, str(port), protocol, timeout,
                        input=pod_code, capture=True)
            actual = json.loads(wire)
            if actual is expected:
                break
        return {"case": "allowed-identity" if expected else identity,
                "caller": metadata["namespace"] + "/" + pod["spec"]["serviceAccountName"],
                "probe": metadata["name"],
                "endpoint": f"{address}:{port}", "expected": expected,
                "allowed": actual, "attempts": attempt, "pass": actual is expected}

    try:
        apply(list(probes.values()))
        for namespace in {d["metadata"]["namespace"] for d in probes.values()}:
            kube("-n", namespace, "wait", "--for=jsonpath={.status.phase}=Running",
                 "pod", "-l", f"mesh.ecommerce/data-test={run_id}", "--timeout=120s")
        with ThreadPoolExecutor(max_workers=4) as pool:
            results = list(pool.map(check, cases))
        args.out.parent.mkdir(parents=True, exist_ok=True)
        args.out.write_text(json.dumps(results, indent=2) + "\n", encoding="utf-8")
        for result in results:
            if not result["pass"]:
                print(json.dumps(result))
        print(f"Data mesh access: {sum(r['pass'] for r in results)}/{len(results)} passed")
        return 0 if all(r["pass"] for r in results) else 1
    finally:
        for namespace in {d["metadata"]["namespace"] for d in probes.values()}:
            kube("-n", namespace, "delete", "pod", "-l", f"mesh.ecommerce/data-test={run_id}",
                 "--ignore-not-found", "--wait=false")


if __name__ == "__main__":
    if sys.argv[1:2] == ["--wire"]:
        print(json.dumps(reachable(sys.argv[2], int(sys.argv[3]), sys.argv[4], int(sys.argv[5]))))
    else:
        sys.exit(main())
