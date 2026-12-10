import argparse
import json
import pathlib
import subprocess
import sys
import time
import uuid


def node_exec(cmd_list, stdin_bytes=None, check=True):
    res = subprocess.run(["docker", "exec", "-i", NODE] + cmd_list, input=stdin_bytes, capture_output=True)
    if check and res.returncode != 0:
        print(f"NODE CMD FAILED: {cmd_list}", flush=True)
        print(res.stdout.decode(errors="replace"), res.stderr.decode(errors="replace"), flush=True)
        sys.exit(1)
    return res

def kctl(args, stdin_bytes=None, check=True):
    return node_exec(["kubectl", "--kubeconfig=/etc/kubernetes/admin.conf"] + args, stdin_bytes=stdin_bytes, check=check)

def psql_exec(pod, db, sql):
    return kctl(["-n", "data", "exec", "-i", pod, "-c", "postgres", "--", "psql", "-X", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", db],
                stdin_bytes=sql.encode("utf-8")).stdout.decode(errors="replace")

def http_json(method, path, headers=None, body=None, ip="198.51.1.1"):
    hdrs = {"X-Real-Ip": ip, "X-Forwarded-For": ip}
    if headers:
        hdrs.update(headers)
    cmd = ["curl", "-sS", "-w", "\n%{http_code}|%{time_total}", "-X", method, f"{GW}{path}"]
    for k, v in hdrs.items():
        cmd += ["-H", f"{k}: {v}"]
    if body is not None:
        cmd += ["-H", "Content-Type: application/json", "-d", json.dumps(body)]
    res = node_exec(cmd, check=False)
    out = res.stdout.decode(errors="replace")
    if "\n" not in out:
        return 0, 0.0, out
    resp_body, meta = out.rsplit("\n", 1)
    parts = meta.strip().split("|")
    code = int(parts[0]) if parts[0].isdigit() else 0
    ms = round(float(parts[1]) * 1000.0, 2) if len(parts) > 1 else 0.0
    return code, ms, resp_body

def run_benchgen(name, targets, rps, duration="15s", workers=120, check_pdp=False, rotate_ips=250):
    tpath = f"/tmp/pkgb-targets-{uuid.uuid4().hex}.json"
    node_exec(["sh", "-c", f"cat > {tpath}"], stdin_bytes=json.dumps(targets).encode("utf-8"))
    cmd = [
        "/usr/local/bin/benchgen",
        "-name", name,
        "-targets", tpath,
        "-rps", str(rps),
        "-duration", duration,
        "-workers", str(workers),
        "-rotate-ips", str(rotate_ips),
    ]
    if check_pdp:
        cmd.append("-check-pdp")
    try:
        res = node_exec(cmd, check=True)
    finally:
        node_exec(["rm", "-f", tpath], check=False)
    data = json.loads(res.stdout.decode("utf-8"))
    print(f"  [{name}] target={rps} rps | achieved={data['achieved_rps']} rps | statuses={data['status_counts']} | degraded={data['degraded_count']} | p50={data['latency_ms']['p50']}ms p95={data['latency_ms']['p95']}ms p99={data['latency_ms']['p99']}ms max={data['latency_ms']['max']}ms", flush=True)
    return data

def scrape_prom(dep, port=8080):
    pod = kctl(["-n", "ecommerce", "get", "pods", "-l", f"app.kubernetes.io/name={dep}", "-o", "jsonpath={.items[0].metadata.name}"]).stdout.decode().strip()
    return kctl(["get", "--raw", f"/api/v1/namespaces/ecommerce/pods/{pod}:{port}/proxy/actuator/prometheus"]).stdout.decode(errors="replace")

def main():
    parser = argparse.ArgumentParser(description="Run Package B workloads against a seeded local kind cluster.")
    parser.add_argument("--node", required=True, help="Docker container name of the kind control-plane node")
    parser.add_argument("--seed-state", required=True, type=pathlib.Path, help="JSON with gateway_url, slugs, products and skus")
    parser.add_argument("--output", required=True, type=pathlib.Path, help="Path for the benchmark results JSON")
    args = parser.parse_args()

    global NODE, GW
    NODE = args.node
    state = json.loads(args.seed_state.read_text(encoding="utf-8"))
    GW = state["gateway_url"]
    slugs = state["slugs"]
    products = state["products"]
    skus = state["skus"]

    print("KIND LOAD AT START:", node_exec(["uptime"]).stdout.decode().strip(), flush=True)
    results = {"timestamp": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()), "gateway_url": GW}

    uniform_targets = [{"method": "GET", "url": f"{GW}/api/v1/storefront/products/{s}"} for s in slugs]
    hot_targets = [{"method": "GET", "url": f"{GW}/api/v1/storefront/products/{s}"} for s in slugs[:10]]

    print("\n=== 1. PDP Open-Loop High-Load (1 replica BFF via Traefik + Istio Ambient, Hot 10) ===", flush=True)
    run_benchgen("warm_hot", hot_targets, rps=40, duration="2s", workers=10, check_pdp=True)
    time.sleep(1)
    results["pdp_1replica_hot"] = {}
    for target_rps, dur in [(300, "15s"), (600, "15s"), (1000, "15s"), (1250, "15s")]:
        results["pdp_1replica_hot"][str(target_rps)] = run_benchgen(
            f"pdp_1r_hot_{target_rps}", hot_targets, rps=target_rps, duration=dur, workers=128, check_pdp=True, rotate_ips=250
        )
        time.sleep(2)

    print("\n=== 2. PDP Open-Loop High-Load (1 replica BFF via Traefik + Istio Ambient, Uniform 120) ===", flush=True)
    run_benchgen("warm_uni120", uniform_targets, rps=40, duration="5s", workers=15, check_pdp=True)
    time.sleep(1)
    results["pdp_1replica_uniform120"] = {}
    for target_rps, dur in [(300, "15s"), (600, "15s"), (1000, "15s"), (1250, "15s")]:
        results["pdp_1replica_uniform120"][str(target_rps)] = run_benchgen(
            f"pdp_1r_uni_{target_rps}", uniform_targets, rps=target_rps, duration=dur, workers=128, check_pdp=True, rotate_ips=250
        )
        time.sleep(2)

    print("\n=== 3. PDP Closed-Loop Saturation Peak (1 replica BFF via Traefik + Istio Ambient) ===", flush=True)
    results["pdp_1replica_saturation_peak"] = run_benchgen(
        "pdp_1r_sat_peak", uniform_targets, rps=0, duration="15s", workers=96, check_pdp=True, rotate_ips=250
    )
    time.sleep(2)

    print("\n=== 4. Provision 40 Buyers with User Profiles + Addresses + Carts for Checkout Benchmark ===", flush=True)
    # Reuse the 40 active accounts from auth_db (latest pkgb_buyer_%)
    acct_out = psql_exec("postgres-0", "auth_db",
                         "SELECT id, email FROM auth.accounts WHERE email LIKE 'pkgb_buyer_%' AND status = 'ACTIVE' ORDER BY created_at DESC LIMIT 40;")
    accts = []
    for ln in acct_out.splitlines():
        if "|" in ln and "@example.com" in ln:
            uid, em = [x.strip() for x in ln.split("|", 1)]
            accts.append((uid, em))
    print(f"  Found {len(accts)} active pkgb buyers in auth_db", flush=True)

    # Ensure user_profiles rows exist in user_service DB so POST /api/v1/users/me/addresses works via real HTTP API!
    prof_sql = ["BEGIN;"]
    for idx, (uid, _) in enumerate(accts):
        prof_sql.append(
            f"INSERT INTO \"user\".user_profiles(id, first_name, last_name) VALUES ('{uid}', 'Bench', 'Buyer {idx}') ON CONFLICT (id) DO NOTHING;"
        )
    prof_sql.append("COMMIT;")
    psql_exec("postgres-0", "user_service", "\n".join(prof_sql))

    pwd = "BenchPassword!1234"
    buyers = []
    for i, (uid, email) in enumerate(accts):
        ip = f"198.51.40.{i+1}"
        lc, _, lb = http_json("POST", "/api/v1/auth/sessions", body={"email": email, "password": pwd}, ip=ip)
        if lc != 200:
            print(f"  WARN login {email}: HTTP {lc} {lb[:120]}", flush=True)
            continue
        token = json.loads(lb).get("access_token")
        auth_hdr = {"Authorization": f"Bearer {token}"}
        # Create address via real User API
        ac, _, ab = http_json("POST", "/api/v1/users/me/addresses", headers=auth_hdr, body={
            "recipient_name": f"Bench Buyer {i}",
            "recipient_phone": f"+84901234{i:03d}",
            "address_line": f"{100+i} Lang Ha",
            "province_code": "01",
            "district_code": "001",
            "ward_code": "00001",
        }, ip=ip)
        addr_id = None
        if ac in (200, 201):
            addr_id = json.loads(ab).get("id")
        else:
            # Check existing addresses via GET
            gc, _, gb = http_json("GET", "/api/v1/users/me/addresses", headers=auth_hdr, ip=ip)
            if gc == 200:
                addrs = json.loads(gb).get("addresses", [])
                if addrs:
                    addr_id = addrs[0].get("id")
        if not addr_id:
            print(f"  WARN address {i}: HTTP {ac} {ab[:120]}", flush=True)
            continue
        # Ensure at least 1 SKU in cart
        sku1 = skus[(i * 2) % len(skus)]
        http_json("POST", "/api/v1/carts/mine/items",
                  headers={**auth_hdr, "Idempotency-Key": str(uuid.uuid4())},
                  body={"sku_id": sku1["sku_id"], "delta": 1}, ip=ip)
        buyers.append({"id": uid, "email": email, "token": token, "address_id": addr_id, "ip": ip})

    print(f"  Ready {len(buyers)} buyers with valid profiles, addresses, and carts!", flush=True)

    print("\n=== 5. Cart Read (200 & 500 req/s) + Cart Add (150 req/s, real Product.GetSku gRPC) ===", flush=True)
    cart_read_targets = [
        {"method": "GET", "url": f"{GW}/api/v1/carts/mine", "headers": {"Authorization": f"Bearer {b['token']}"}}
        for b in buyers
    ]
    cart_add_targets = []
    for k in range(160):
        b = buyers[k % len(buyers)]
        sku = skus[k % 40]
        cart_add_targets.append({
            "method": "POST",
            "url": f"{GW}/api/v1/carts/mine/items",
            "headers": {
                "Authorization": f"Bearer {b['token']}",
                "Content-Type": "application/json",
                "Idempotency-Key": "{{SEQ}}",
            },
            "body": json.dumps({"sku_id": sku["sku_id"], "delta": 1}),
        })
    results["cart_read_200rps"] = run_benchgen("cart_read_200", cart_read_targets, rps=200, duration="15s", workers=80, rotate_ips=200)
    time.sleep(1)
    results["cart_read_500rps"] = run_benchgen("cart_read_500", cart_read_targets, rps=500, duration="15s", workers=120, rotate_ips=200)
    time.sleep(1)
    results["cart_add_150rps"] = run_benchgen("cart_add_150", cart_add_targets, rps=150, duration="10s", workers=60, rotate_ips=200)
    time.sleep(2)

    print("\n=== 6. Checkout Preview & Voucher Options (40 buyers x 3 rounds = 120 Previews + 120 Vouchers) ===", flush=True)
    preview_lat = []
    preview_statuses = {}
    preview_errors = []
    voucher_lat = []
    voucher_statuses = {}
    voucher_errors = []
    for rnd in range(3):
        for b in buyers:
            idem = str(uuid.uuid4())
            pc, pms, pb = http_json("POST", "/api/v1/checkout/preview",
                                    headers={"Authorization": f"Bearer {b['token']}", "Idempotency-Key": idem},
                                    body={"delivery_address_id": b["address_id"]}, ip=b["ip"])
            preview_statuses[str(pc)] = preview_statuses.get(str(pc), 0) + 1
            preview_lat.append(pms)
            if pc != 200 and len(preview_errors) < 5:
                preview_errors.append(f"HTTP {pc}: {pb[:160]}")
            if pc == 200:
                tok = json.loads(pb).get("checkout_token")
                if tok:
                    vc, vms, vb = http_json("GET", f"/api/v1/checkout/previews/{tok}/voucher-options",
                                            headers={"Authorization": f"Bearer {b['token']}"}, ip=b["ip"])
                    voucher_statuses[str(vc)] = voucher_statuses.get(str(vc), 0) + 1
                    voucher_lat.append(vms)
                    if vc != 200 and len(voucher_errors) < 5:
                        voucher_errors.append(f"HTTP {vc}: {vb[:160]}")
    preview_lat.sort()
    voucher_lat.sort()
    def pctl(arr, p):
        if not arr: return 0.0
        idx = max(0, min(len(arr)-1, int((p/100.0)*len(arr) + 0.9999) - 1))
        return round(arr[idx], 2)
    results["checkout_preview"] = {
        "count": len(preview_lat), "statuses": preview_statuses, "error_samples": preview_errors,
        "p50_ms": pctl(preview_lat, 50), "p95_ms": pctl(preview_lat, 95), "p99_ms": pctl(preview_lat, 99), "max_ms": max(preview_lat) if preview_lat else 0,
    }
    results["checkout_voucher_options"] = {
        "count": len(voucher_lat), "statuses": voucher_statuses, "error_samples": voucher_errors,
        "p50_ms": pctl(voucher_lat, 50), "p95_ms": pctl(voucher_lat, 95), "p99_ms": pctl(voucher_lat, 99), "max_ms": max(voucher_lat) if voucher_lat else 0,
    }
    print(f"  Checkout Preview:         {results['checkout_preview']}", flush=True)
    print(f"  Checkout Voucher Options: {results['checkout_voucher_options']}", flush=True)

    print("\n=== 7. Real-Time Event-Driven Freshness Proof (Kafka t.inventory.stock.events.v1 -> PDP BFF) ===", flush=True)
    test_slug = slugs[0]
    test_sku = products[test_slug]["skus"][0]
    _, _, before_body = http_json("GET", f"/api/v1/storefront/products/{test_slug}", ip="198.51.99.1")
    before_status = "OTHER"
    try:
        for sk in json.loads(before_body).get("skus", []):
            if sk.get("sku_id") == test_sku or sk.get("id") == test_sku:
                before_status = sk.get("availability_status")
    except Exception:
        pass
    evt_oos = json.dumps({
        "specversion": "1.0", "id": str(uuid.uuid4()), "type": "inventory.sku-availability-changed.v1",
        "source": "/services/inventory", "subject": f"sku-availability/{test_sku}",
        "time": "2026-12-10T15:20:00Z",
        "data": {"sku_id": test_sku, "is_in_stock": False, "availability_revision": 2001, "observed_at": "2026-12-10T15:20:00Z"}
    })
    prod_cmd = f"""cat <<'EOF' > /tmp/kprod.properties
security.protocol=SASL_PLAINTEXT
sasl.mechanism=SCRAM-SHA-512
sasl.jaas.config=org.apache.kafka.common.security.scram.ScramLoginModule required username="kafka-admin" password="kafka-admin-local-dev";
EOF
echo '{evt_oos}' | kafka-console-producer --bootstrap-server kafka.data.svc.cluster.local:9092 --producer.config /tmp/kprod.properties --topic t.inventory.stock.events.v1
rm -f /tmp/kprod.properties
"""
    kctl(["-n", "data", "exec", "-i", "kafka-0", "--", "bash", "-e"], stdin_bytes=prod_cmd.encode("utf-8"))
    t_committed = time.time()
    commit_to_visible_ms = None
    after_oos = None
    for _ in range(30):
        _, _, b_chk = http_json("GET", f"/api/v1/storefront/products/{test_slug}", ip="198.51.99.2")
        try:
            for sk in json.loads(b_chk).get("skus", []):
                if sk.get("sku_id") == test_sku or sk.get("id") == test_sku:
                    after_oos = sk.get("availability_status")
                    if after_oos == "OUT_OF_STOCK":
                        commit_to_visible_ms = round((time.time() - t_committed) * 1000.0, 1)
                        break
        except Exception:
            pass
        if commit_to_visible_ms is not None:
            break
        time.sleep(0.1)
    evt_in = json.dumps({
        "specversion": "1.0", "id": str(uuid.uuid4()), "type": "inventory.sku-availability-changed.v1",
        "source": "/services/inventory", "subject": f"sku-availability/{test_sku}",
        "time": "2026-12-10T15:20:05Z",
        "data": {"sku_id": test_sku, "is_in_stock": True, "availability_revision": 2002, "observed_at": "2026-12-10T15:20:05Z"}
    })
    kctl(["-n", "data", "exec", "-i", "kafka-0", "--", "bash", "-e"], stdin_bytes=prod_cmd.replace(evt_oos, evt_in).encode("utf-8"))
    results["event_freshness_proof"] = {
        "slug": test_slug, "sku_id": test_sku, "before": before_status,
        "after_kafka_event": after_oos, "commit_to_visible_ms": commit_to_visible_ms
    }
    print(f"  Event Freshness Proof: {results['event_freshness_proof']}", flush=True)

    print("\n=== 8. Telemetry: Idle Postgres Isolation + ZGC GC Pauses + CB States ===", flush=True)
    def sample_pg_xact(pod):
        sql = "SELECT datname, xact_commit + xact_rollback FROM pg_stat_database WHERE datname NOT IN ('postgres','template0','template1');"
        def read_once():
            out = psql_exec(pod, "postgres", sql)
            m = {}
            for ln in out.splitlines():
                if "|" in ln:
                    k, v = [x.strip() for x in ln.split("|", 1)]
                    if v.isdigit():
                        m[k] = int(v)
            return m
        a = read_once()
        time.sleep(10)
        b = read_once()
        rates = {k: round((b.get(k, 0) - a.get(k, 0)) / 10.0, 2) for k in b}
        return {"total_xact_per_sec": round(sum(rates.values()), 2), "by_db": rates}

    time.sleep(3)
    pg_catalog = sample_pg_xact("postgres-0")
    pg_ops = sample_pg_xact("postgres-ops-0")
    results["idle_postgres_isolation"] = {"postgres_catalog_tier": pg_catalog, "postgres_ops_tier": pg_ops}
    print(f"  Idle Postgres Catalog Tier: {pg_catalog['total_xact_per_sec']} xact/s ({pg_catalog['by_db']})", flush=True)
    print(f"  Idle Postgres Ops Tier:     {pg_ops['total_xact_per_sec']} xact/s ({pg_ops['by_db']})", flush=True)

    prom = scrape_prom("product-detail-bff", 8080)
    zgc_lines = [l for l in prom.splitlines() if not l.startswith("#") and (
        l.startswith("jvm_gc_pause_seconds") or l.startswith("resilience4j_circuitbreaker_state")
        or l.startswith("pdp_read_model_requests_total") or l.startswith("pdp_catalog_cache_requests_total")
        or l.startswith("pdp_dependency_calls_seconds_count")
    )]
    results["pdp_bff_prometheus_excerpt"] = zgc_lines
    for l in zgc_lines:
        if "jvm_gc_pause_seconds_max" in l or "circuitbreaker_state" in l or "pdp_read_model" in l:
            print("  METRIC:", l, flush=True)

    out_path = args.output
    out_path.write_text(json.dumps(results, indent=2), encoding="utf-8")
    print(f"\nSAVED CLEAN RESULTS TO {out_path}", flush=True)

if __name__ == "__main__":
    main()
