#!/usr/bin/env python3
"""Deterministic full-Compose-stack benchmark for Wave 0 -> Wave 4 A/B comparisons.

Tests all hot paths end-to-end through Traefik (http://127.0.0.1:8088) at strict original SLAs:
  1. System Idle Telemetry (Postgres total/active conns, idle xact/s, Redis ops/s, Docker CPU/RAM)
  2. PDP BFF Burst (GET /api/v1/storefront/products/{slug})
  3. Cart Read Burst (GET /api/v1/carts/mine -> gateway-auth + Cart + Product gRPC)
  4. Checkout Preview Burst c=16 & c=24 (50% with voucher -> full Wave 1-4 fan-out)
  5. Checkout Preview Idempotent Replay Burst (fast-path peek_preview)
  6. Voucher Options Burst (GET /api/v1/checkout/previews/{token}/voucher-options)
"""
import argparse
import concurrent.futures
import hashlib
import http.client
import json
import math
import os
import re
import subprocess
import sys
import threading
import time
import urllib.parse
import uuid
from pathlib import Path

GATEWAY = "http://127.0.0.1:8088"
PASSWORD = "Bench-Local-Pass-2026!"
NUM_USERS = 18
NUM_PRODUCTS = 120
NUM_PUBLIC_PROMOS = 15


def det_uuid(label: str) -> str:
    h = hashlib.md5(label.encode()).hexdigest()
    return f"{h[0:8]}-{h[8:12]}-{h[12:16]}-{h[16:20]}-{h[20:32]}"


def run_cmd(args, input_text=None, check=True):
    res = subprocess.run(
        args,
        input=input_text,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    if check and res.returncode != 0:
        raise RuntimeError(f"Command failed ({res.returncode}): {' '.join(args)}\nSTDERR: {res.stderr}\nSTDOUT: {res.stdout}")
    return res.stdout


def psql(db: str, query: str) -> str:
    return run_cmd(
        ["docker", "exec", "-i", "postgres", "psql", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", db, "-At"],
        input_text=query,
    ).strip()


def redis_cli(container: str, *args: str) -> str:
    return run_cmd(["docker", "exec", container, "redis-cli", *args]).strip()


class KeepAliveClient:
    """Thread-local HTTP/1.1 keep-alive client so realistic socket reuse is exercised."""

    def __init__(self, base_url: str, timeout: float = 8.0):
        parsed = urllib.parse.urlparse(base_url)
        self.host = parsed.hostname
        self.port = parsed.port or (443 if parsed.scheme == "https" else 80)
        self.timeout = timeout
        self._local = threading.local()

    def _conn(self):
        conn = getattr(self._local, "conn", None)
        if conn is None:
            conn = http.client.HTTPConnection(self.host, self.port, timeout=self.timeout)
            self._local.conn = conn
        return conn

    def _reset(self):
        conn = getattr(self._local, "conn", None)
        if conn is not None:
            try:
                conn.close()
            except Exception:
                pass
            self._local.conn = None

    def request(self, method: str, path: str, headers=None, body=None):
        hdrs = {"Connection": "keep-alive", "Accept": "application/json"}
        if headers:
            hdrs.update(headers)
        payload = None
        if body is not None:
            payload = json.dumps(body).encode("utf-8") if not isinstance(body, (bytes, str)) else (
                body.encode("utf-8") if isinstance(body, str) else body
            )
            hdrs.setdefault("Content-Type", "application/json")
        t0 = time.perf_counter()
        try:
            conn = self._conn()
            conn.request(method, path, body=payload, headers=hdrs)
            resp = conn.getresponse()
            raw = resp.read()
            elapsed_ms = (time.perf_counter() - t0) * 1000.0
            status = resp.status
            data = None
            if raw:
                try:
                    data = json.loads(raw.decode("utf-8", errors="replace"))
                except Exception:
                    data = raw.decode("utf-8", errors="replace")[:200]
            return status, elapsed_ms, data, None
        except TimeoutError as e:
            self._reset()
            return 0, (time.perf_counter() - t0) * 1000.0, None, f"timeout:{e}"
        except Exception as e:
            self._reset()
            return 0, (time.perf_counter() - t0) * 1000.0, None, f"{type(e).__name__}:{e}"


def seed_all():
    print("[seed] 1/6 Seeding product_service (3-level categories, attributes, 120 products, SKUs, media)...")
    psql("product_service", f"""
BEGIN;
CREATE TEMP TABLE leaf AS
SELECT row_number() OVER (ORDER BY r, m, l) - 1 AS leaf_no, r, m, l FROM
    generate_series(1, 4) r, generate_series(1, 4) m, generate_series(1, 5) l;

INSERT INTO categories (category_id, parent_id, name, slug)
SELECT md5('bcat-r' || r)::uuid, NULL, 'Nganh hang ' || r, 'bench-nganh-' || r
FROM generate_series(1, 4) r ON CONFLICT DO NOTHING;

INSERT INTO categories (category_id, parent_id, name, slug)
SELECT md5('bcat-r' || r || '-m' || m)::uuid, md5('bcat-r' || r)::uuid, 'Nhom ' || r || '.' || m, 'bench-nhom-' || r || '-' || m
FROM generate_series(1, 4) r, generate_series(1, 4) m ON CONFLICT DO NOTHING;

INSERT INTO categories (category_id, parent_id, name, slug)
SELECT md5('bcat-r' || r || '-m' || m || '-l' || l)::uuid, md5('bcat-r' || r || '-m' || m)::uuid,
       'Danh muc ' || r || '.' || m || '.' || l, 'bench-dm-' || r || '-' || m || '-' || l
FROM leaf ON CONFLICT DO NOTHING;

INSERT INTO attributes (attribute_id, code, name, value_type) VALUES
    (md5('battr-brand')::uuid, 'b_brand', 'Thuong hieu', 'SELECT'),
    (md5('battr-material')::uuid, 'b_material', 'Chat lieu', 'TEXT'),
    (md5('battr-color')::uuid, 'b_color', 'Mau sac', 'SELECT'),
    (md5('battr-size')::uuid, 'b_size', 'Kich co', 'SELECT')
ON CONFLICT DO NOTHING;

INSERT INTO attribute_options (option_id, attribute_id, code, label, sort_order)
SELECT md5('bopt-brand-' || b)::uuid, md5('battr-brand')::uuid, 'bb' || b, 'Brand ' || b, b
FROM generate_series(1, 8) b ON CONFLICT DO NOTHING;

INSERT INTO attribute_options (option_id, attribute_id, code, label, sort_order)
SELECT md5('bopt-color-' || c.code)::uuid, md5('battr-color')::uuid, c.code, c.label, c.ord
FROM (VALUES ('den','Den',1),('trang','Trang',2),('do','Do',3),('xanh','Xanh',4),('vang','Vang',5)) AS c(code,label,ord)
ON CONFLICT DO NOTHING;

INSERT INTO attribute_options (option_id, attribute_id, code, label, sort_order)
SELECT md5('bopt-size-' || s.code)::uuid, md5('battr-size')::uuid, s.code, upper(s.code), s.ord
FROM (VALUES ('s',1),('m',2),('l',3),('xl',4)) AS s(code,ord)
ON CONFLICT DO NOTHING;

INSERT INTO category_attributes (category_id, attribute_id, is_required, is_variant)
SELECT md5('bcat-r' || r || '-m' || m || '-l' || l)::uuid, md5('battr-' || a.code)::uuid, false, a.variant
FROM leaf, (VALUES ('brand', false), ('material', false), ('color', true), ('size', true)) AS a(code, variant)
ON CONFLICT DO NOTHING;

INSERT INTO products (product_id, category_id, name, slug, description, attributes_json, status, catalog_revision)
SELECT md5('bench-p-' || i)::uuid,
       (SELECT md5('bcat-r' || r || '-m' || m || '-l' || l)::uuid FROM leaf WHERE leaf_no = i % 80),
       'San pham Bench ' || i,
       'bench-prod-' || lpad(i::text, 4, '0'),
       repeat('Mo ta san pham benchmark ' || i || ' chat luong cao dong goi can than. ', 6),
       jsonb_build_object('b_brand', 'bb' || (1 + i % 8), 'b_material', 'cotton ' || (i % 7) || '%'),
       'ACTIVE', 1
FROM generate_series(1, {NUM_PRODUCTS}) i ON CONFLICT DO NOTHING;

INSERT INTO product_skus (sku_id, product_id, sku_code, base_price_vnd, selling_price_vnd, status, variant_attributes_json)
SELECT md5('bench-s-' || i || '-' || k)::uuid, md5('bench-p-' || i)::uuid,
       'BSKU-' || i || '-' || k,
       200000 + (i * 1000),
       180000 + (i * 1000),
       'ACTIVE',
       jsonb_build_object('b_color', (ARRAY['den','trang','do','xanh','vang'])[1 + (i + k) % 5],
                          'b_size', (ARRAY['s','m','l','xl'])[k])
FROM generate_series(1, {NUM_PRODUCTS}) i, generate_series(1, 3) k
ON CONFLICT DO NOTHING;

INSERT INTO product_media (media_id, product_id, sku_id, media_type, storage_key, alt_text, sort_order)
SELECT md5('bench-m-' || i || '-' || n)::uuid, md5('bench-p-' || i)::uuid, NULL, 'IMAGE',
       'products/' || md5('bench-p-' || i) || '/g-' || n || '.jpg', 'Anh ' || n, n
FROM generate_series(1, {NUM_PRODUCTS}) i, generate_series(1, 5) n
ON CONFLICT DO NOTHING;

INSERT INTO product_media (media_id, product_id, sku_id, media_type, storage_key, alt_text, sort_order)
SELECT md5('bench-ms-' || s.sku_id)::uuid, s.product_id, s.sku_id, 'IMAGE',
       'products/' || s.product_id || '/sku-' || s.sku_code || '.jpg', 'Anh SKU', 0
FROM product_skus s WHERE s.sku_code LIKE 'BSKU-%'
ON CONFLICT DO NOTHING;
COMMIT;
ANALYZE;
""")

    print("[seed] 2/6 Seeding inventory_service (2 warehouses, stock_position, sku_availability_state)...")
    wh1 = det_uuid("bench-wh-1")
    wh2 = det_uuid("bench-wh-2")
    psql("inventory_service", f"""
BEGIN;
INSERT INTO warehouse(warehouse_id, name, address, is_active, operational_state, fulfillment_priority, revision, created_at, updated_at)
VALUES
  ('{wh1}', 'Bench WH North', '{{"line1":"1 North St","ward":"00001","district":"001","city":"01","country":"VN"}}', true, 'NORMAL', 1, 1, now(), now()),
  ('{wh2}', 'Bench WH South', '{{"line1":"2 South St","ward":"26734","district":"760","city":"79","country":"VN"}}', true, 'NORMAL', 2, 1, now(), now())
ON CONFLICT DO NOTHING;

INSERT INTO stock_position(warehouse_id, sku_id, on_hand, available_to_sell, reserved, committed, quarantine, revision, updated_at)
SELECT w.wh, md5('bench-s-' || i || '-' || k)::uuid::text, 1000000, 1000000, 0, 0, 0, 1, now()
FROM (VALUES ('{wh1}'), ('{wh2}')) AS w(wh), generate_series(1, {NUM_PRODUCTS}) i, generate_series(1, 3) k
ON CONFLICT DO NOTHING;

INSERT INTO sku_availability_state(sku_id, is_in_stock, availability_revision, evaluated_at)
SELECT md5('bench-s-' || i || '-' || k)::uuid::text, true, 1, now()
FROM generate_series(1, {NUM_PRODUCTS}) i, generate_series(1, 3) k
ON CONFLICT DO NOTHING;
COMMIT;
ANALYZE;
""")

    print("[seed] 3/6 Seeding review_service (reviews + product_rating_aggregates)...")
    psql("review_service", f"""
BEGIN;
SET search_path TO review, public;
INSERT INTO review_eligibilities (id, order_id, product_id, sku_id, owner_user_id, status, completed_at, expires_at, claimed_at, created_at, updated_at)
SELECT md5('brevelig-' || i || '-' || g)::uuid, 'bench-ord-' || i || '-' || g, md5('bench-p-' || i)::uuid,
       md5('bench-s-' || i || '-1')::uuid::text, md5('bench-buyer-' || (1 + g % {NUM_USERS}))::uuid,
       'CLAIMED', now() - interval '10 days', now() + interval '20 days', now() - interval '9 days',
       now() - interval '10 days', now() - interval '9 days'
FROM generate_series(1, {NUM_PRODUCTS}) i, generate_series(1, 6) g
ON CONFLICT DO NOTHING;

INSERT INTO reviews (id, eligibility_id, product_id, sku_id, author_display_name, rating, content, status, has_media, created_at, updated_at)
SELECT md5('brev-' || i || '-' || g)::uuid, md5('brevelig-' || i || '-' || g)::uuid, md5('bench-p-' || i)::uuid,
       md5('bench-s-' || i || '-1')::uuid::text, 'Nguoi mua ' || g,
       CASE WHEN g % 5 = 0 THEN 4 ELSE 5 END,
       'San pham rat tot, dung mo ta, dong goi can than va giao nhanh.',
       'APPROVED', false, now() - (g || ' days')::interval, now() - (g || ' days')::interval
FROM generate_series(1, {NUM_PRODUCTS}) i, generate_series(1, 6) g
ON CONFLICT DO NOTHING;

INSERT INTO product_rating_aggregates (product_id, total_1_star, total_2_star, total_3_star, total_4_star, total_5_star, total_with_media, total_reviews, average_rating)
SELECT md5('bench-p-' || i)::uuid, 0, 0, 0, 1, 5, 0, 6, 4.83
FROM generate_series(1, {NUM_PRODUCTS}) i
ON CONFLICT DO NOTHING;
COMMIT;
ANALYZE;
""")

    print("[seed] 4/6 Seeding auth_db & user_service (18 verified buyers + addresses)...")
    # Register 1 real account to get a valid Argon2id password hash generated by auth-service
    client = KeepAliveClient(GATEWAY, timeout=10.0)
    seed_email = "bench-seed-template@technova.test"
    status, _, body, err = client.request("POST", "/api/v1/auth/registrations", body={
        "email": seed_email, "password": PASSWORD, "confirm_password": PASSWORD
    })
    if status not in (200, 201, 202, 409):
        raise RuntimeError(f"Template registration failed: status={status} err={err} body={body}")
    pw_hash = psql("auth_db", f"SELECT password_hash FROM auth.accounts WHERE email_normalized = '{seed_email}' LIMIT 1;")
    if not pw_hash:
        raise RuntimeError("Could not retrieve password_hash from auth_db")
    pw_hash_escaped = pw_hash.replace("'", "''")

    user_rows = []
    role_rows = []
    profile_rows = []
    addr_rows = []
    for i in range(1, NUM_USERS + 1):
        uid = det_uuid(f"bench-buyer-{i}")
        aid = det_uuid(f"bench-addr-{i}")
        email = f"bench-buyer-{i}@technova.test"
        user_rows.append(f"('{uid}','{email}','{email}','{pw_hash_escaped}','ACTIVE',0,now(),now(),now())")
        role_rows.append(f"('{uid}','USER')")
        profile_rows.append(f"('{uid}','Bench','Buyer {i}')")
        addr_rows.append(f"('{aid}','{uid}',true,'Bench Buyer {i}','+849012345{i:02d}','{i} Bench Street','79','760','26734')")

    psql("auth_db", f"""
BEGIN;
INSERT INTO auth.accounts (id, email, email_normalized, password_hash, status, failed_login_count, password_changed_at, created_at, updated_at)
VALUES {','.join(user_rows)}
ON CONFLICT (email_normalized) DO UPDATE SET status = 'ACTIVE', password_hash = EXCLUDED.password_hash;
INSERT INTO auth.account_roles (account_id, role_code)
VALUES {','.join(role_rows)}
ON CONFLICT DO NOTHING;
COMMIT;
""")

    psql("user_service", f"""
BEGIN;
INSERT INTO "user".user_profiles (id, first_name, last_name)
VALUES {','.join(profile_rows)}
ON CONFLICT DO NOTHING;
INSERT INTO "user".user_addresses (id, user_id, is_default, recipient_name, recipient_phone, address_line, province_code, district_code, ward_code)
VALUES {','.join(addr_rows)}
ON CONFLICT DO NOTHING;
COMMIT;
ANALYZE;
""")

    print(f"[seed] 5/6 Seeding promotion_service (1 published campaign + {NUM_PUBLIC_PROMOS} active public promotions + wallets)...")
    psql("promotion_service", f"""
BEGIN;
INSERT INTO campaigns(code, name, publication_status, start_time, end_time, revision, created_by, updated_by)
VALUES('BENCH-CAMP-1', 'Benchmark Campaign', 'PUBLISHED', now() - interval '1 hour', now() + interval '7 days', 1, 'bench', 'bench')
ON CONFLICT (code) DO NOTHING;

INSERT INTO promotions(campaign_id, code, name, distribution_mode, discount_type, discount_value, min_order_amount_vnd, conditions_rule, rule_schema_version, validity_mode, is_enabled)
SELECT c.id,
       'BENCH-VOUCHER-' || p,
       'Voucher Bench ' || p,
       'PUBLIC_SAVE',
       CASE WHEN p % 2 = 0 THEN 'FIXED_VND' ELSE 'PERCENTAGE' END,
       CASE WHEN p % 2 = 0 THEN 15000 + p * 1000 ELSE 500 + p * 50 END,
       100000,
       '{{"node_type":"LOGICAL","operator":"AND","children":[{{"node_type":"CONDITION","operator":"GREATER_THAN_OR_EQUAL","field":"cart.total_amount","value":100000}}]}}'::jsonb,
       1, 'CAMPAIGN_END', true
FROM campaigns c, generate_series(1, {NUM_PUBLIC_PROMOS}) p
WHERE c.code = 'BENCH-CAMP-1'
ON CONFLICT DO NOTHING;

INSERT INTO promotion_budgets(promotion_id, total_redemption_quantity, total_budget_vnd)
SELECT p.id, 1000000, 1000000000000
FROM promotions p WHERE p.code LIKE 'BENCH-VOUCHER-%'
ON CONFLICT DO NOTHING;

INSERT INTO user_coupon_wallets(user_id, promotion_id, status, saved_at, expired_at)
SELECT md5('bench-buyer-' || u)::uuid, p.id, 'SAVED', now(), now() + interval '7 days'
FROM generate_series(1, {NUM_USERS}) u
CROSS JOIN promotions p
WHERE p.code IN ('BENCH-VOUCHER-1', 'BENCH-VOUCHER-2', 'BENCH-VOUCHER-3')
ON CONFLICT DO NOTHING;
COMMIT;
ANALYZE;
""")

    print("[seed] 6/6 Logging in 18 buyers & seeding their carts (3 SKUs across 3 categories each)...")
    tokens = login_users(Path(__file__).resolve().parent / "bench-tokens.json")
    for i, u in enumerate(tokens, start=1):
        # 3 SKUs from 3 different products (spanning 3 different 3-level categories)
        for k in range(3):
            prod_idx = 1 + ((i * 7 + k * 13) % NUM_PRODUCTS)
            sku_id = det_uuid(f"bench-s-{prod_idx}-{(k % 3) + 1}")
            ok = False
            last = None
            for attempt in range(10):
                st, _, b, e = client.request(
                    "POST",
                    "/api/v1/carts/mine/items",
                    headers={"Authorization": f"Bearer {u['token']}", "Idempotency-Key": det_uuid(f"cart-seed-{i}-{k}")},
                    body={"sku_id": sku_id, "delta": 1},
                )
                last = (st, e, b)
                if st in (200, 201):
                    ok = True
                    break
                if st in (503, 429, 0):
                    time.sleep(1.0)
                    continue
                break
            if not ok:
                raise RuntimeError(f"Cart seed failed user {i} sku {sku_id}: status={last[0]} err={last[1]} body={last[2]}")
    print(f"[seed] DONE! Seeded {NUM_PRODUCTS} products, {NUM_USERS} buyers with carts & {NUM_PUBLIC_PROMOS} promotions.")


def login_users(token_cache_path: Path = None):
    if token_cache_path and token_cache_path.exists():
        cached = json.loads(token_cache_path.read_text(encoding="utf-8"))
        if time.time() < cached.get("expires_at", 0) - 60 and len(cached.get("users", [])) == NUM_USERS:
            return cached["users"]
    client = KeepAliveClient(GATEWAY, timeout=10.0)
    users = []
    for i in range(1, NUM_USERS + 1):
        email = f"bench-buyer-{i}@technova.test"
        st, _, data, err = client.request("POST", "/api/v1/auth/sessions", body={
            "email": email, "password": PASSWORD, "device_name": "bench"
        })
        if st != 200 or not isinstance(data, dict) or not data.get("access_token"):
            raise RuntimeError(f"Login failed for {email}: status={st} err={err} body={data}")
        users.append({
            "index": i,
            "user_id": det_uuid(f"bench-buyer-{i}"),
            "address_id": det_uuid(f"bench-addr-{i}"),
            "token": data["access_token"],
        })
        time.sleep(0.15)
    if token_cache_path:
        token_cache_path.write_text(json.dumps({"expires_at": time.time() + 840, "users": users}, indent=2), encoding="utf-8")
    return users


def pct(sorted_vals, p):
    if not sorted_vals:
        return None
    idx = min(len(sorted_vals) - 1, max(0, math.ceil(p * len(sorted_vals)) - 1))
    return round(sorted_vals[idx], 2)


def run_scenario(name, tasks, concurrency, fn):
    results = []
    t_start = time.perf_counter()
    with concurrent.futures.ThreadPoolExecutor(max_workers=concurrency) as pool:
        futs = [pool.submit(fn, t) for t in tasks]
        for f in concurrent.futures.as_completed(futs):
            results.append(f.result())
    wall_s = time.perf_counter() - t_start
    latencies = sorted(r["ms"] for r in results)
    ok_2xx = sum(1 for r in results if 200 <= r["status"] < 300)
    err_4xx = sum(1 for r in results if 400 <= r["status"] < 500)
    err_5xx = sum(1 for r in results if r["status"] >= 500)
    timeouts = sum(1 for r in results if r["status"] == 0 and (r["err"] or "").startswith("timeout"))
    net_err = sum(1 for r in results if r["status"] == 0 and not (r["err"] or "").startswith("timeout"))
    err_codes = {}
    for r in results:
        if not (200 <= r["status"] < 300):
            key = f"{r['status']}:{r.get('code') or r.get('err') or ''}"
            err_codes[key] = err_codes.get(key, 0) + 1
    summary = {
        "name": name,
        "requests": len(results),
        "concurrency": concurrency,
        "wall_s": round(wall_s, 3),
        "rps": round(len(results) / wall_s, 2) if wall_s > 0 else 0,
        "ok_2xx": ok_2xx,
        "err_4xx": err_4xx,
        "err_5xx": err_5xx,
        "timeouts": timeouts,
        "net_err": net_err,
        "error_rate_pct": round(((len(results) - ok_2xx) / len(results)) * 100.0, 2) if results else 0.0,
        "p50_ms": pct(latencies, 0.50),
        "p95_ms": pct(latencies, 0.95),
        "p99_ms": pct(latencies, 0.99),
        "max_ms": round(max(latencies), 2) if latencies else None,
        "errors_breakdown": err_codes,
    }
    return summary, results


def measure_idle_telemetry(window_s=10.0):
    q_xact = "SELECT COALESCE(SUM(xact_commit + xact_rollback), 0) FROM pg_stat_database;"
    q_conns = "SELECT count(*), count(*) FILTER (WHERE state='active'), count(*) FILTER (WHERE state='idle in transaction') FROM pg_stat_activity;"
    x1 = int(psql("postgres", q_xact))
    r1_ops = int(re.search(r"total_commands_processed:(\d+)", redis_cli("redis", "INFO", "stats")).group(1))
    cr1_ops = int(re.search(r"total_commands_processed:(\d+)", redis_cli("checkout-redis", "INFO", "stats")).group(1))
    t0 = time.perf_counter()
    time.sleep(window_s)
    dt = time.perf_counter() - t0
    x2 = int(psql("postgres", q_xact))
    r2_ops = int(re.search(r"total_commands_processed:(\d+)", redis_cli("redis", "INFO", "stats")).group(1))
    cr2_ops = int(re.search(r"total_commands_processed:(\d+)", redis_cli("checkout-redis", "INFO", "stats")).group(1))
    conns = psql("postgres", q_conns).split("|")
    stats_out = run_cmd(["docker", "stats", "--no-stream", "--format", "{{.Name}}|{{.CPUPerc}}|{{.MemUsage}}"])
    total_cpu = 0.0
    total_mem_mib = 0.0
    for line in stats_out.splitlines():
        parts = line.split("|")
        if len(parts) != 3:
            continue
        try:
            total_cpu += float(parts[1].strip().rstrip("%"))
            mem_used = parts[2].split("/")[0].strip()
            if mem_used.endswith("GiB"):
                total_mem_mib += float(mem_used[:-3]) * 1024.0
            elif mem_used.endswith("MiB"):
                total_mem_mib += float(mem_used[:-3])
            elif mem_used.endswith("KiB"):
                total_mem_mib += float(mem_used[:-3]) / 1024.0
        except Exception:
            pass
    return {
        "pg_total_conns": int(conns[0]),
        "pg_active_conns": int(conns[1]),
        "pg_idle_in_tx": int(conns[2]),
        "pg_idle_xact_per_s": round((x2 - x1) / dt, 2),
        "redis_idle_ops_per_s": round((r2_ops - r1_ops) / dt, 2),
        "checkout_redis_idle_ops_per_s": round((cr2_ops - cr1_ops) / dt, 2),
        "docker_idle_cpu_pct": round(total_cpu, 1),
        "docker_total_mem_mib": round(total_mem_mib, 1),
    }


def scrape_prom(port: int, prefixes):
    out = {}
    try:
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
        conn.request("GET", "/actuator/prometheus")
        resp = conn.getresponse()
        text = resp.read().decode("utf-8", errors="replace")
        conn.close()
        for line in text.splitlines():
            if line.startswith("#") or not line.strip():
                continue
            for p in prefixes:
                if line.startswith(p):
                    k, v = line.rsplit(" ", 1)
                    out[k] = float(v)
                    break
    except Exception as e:
        out["scrape_error"] = str(e)
    return out


def run_benchmark(tag: str, out_dir: Path):
    print(f"\n========== BENCHMARK: {tag} ==========")
    promo_id = psql("promotion_service", "SELECT id FROM promotions WHERE code = 'BENCH-VOUCHER-1' LIMIT 1;")
    if not promo_id:
        raise RuntimeError("Benchmark fixtures not seeded! Run with --seed first.")

    # Flush only ephemeral checkout session keys, keep Lua scripts intact
    for pattern in ("checkout:session:*", "checkout:active:*", "checkout:idem:*", "checkout:submit-payload:*", "checkout:result:*"):
        keys = redis_cli("checkout-redis", "--scan", "--pattern", pattern)
        if keys:
            for k in keys.splitlines():
                if k.strip():
                    redis_cli("checkout-redis", "DEL", k.strip())

    users = login_users(Path(__file__).resolve().parent / "bench-tokens.json")
    client = KeepAliveClient(GATEWAY, timeout=8.0)

    # Warmup (identical across all waves)
    print("[bench] Warming up services...")
    for i in range(1, 11):
        client.request("GET", f"/api/v1/storefront/products/bench-prod-{i:04d}")
    for u in users[:6]:
        client.request("GET", "/api/v1/carts/mine", headers={"Authorization": f"Bearer {u['token']}"})
        client.request(
            "POST",
            "/api/v1/checkout/preview",
            headers={"Authorization": f"Bearer {u['token']}", "Idempotency-Key": str(uuid.uuid4())},
            body={"delivery_address_id": u["address_id"], "promotion_id": promo_id},
        )
    time.sleep(2.0)

    print("[bench] Measuring 10s idle telemetry...")
    idle = measure_idle_telemetry(10.0)
    print(f"  Idle: PG conns={idle['pg_total_conns']}, PG idle xact/s={idle['pg_idle_xact_per_s']}, "
          f"Redis ops/s={idle['redis_idle_ops_per_s']}, CPU={idle['docker_idle_cpu_pct']}%, RAM={idle['docker_total_mem_mib']} MiB")

    # S1: PDP BFF Burst (200 reqs @ c=20 across 100 distinct slugs -> exercises Product + Inventory + Review)
    print("[bench] S1: PDP BFF Burst (200 reqs @ c=20)...")
    s1_tasks = [f"/api/v1/storefront/products/bench-prod-{(1 + (i % 100)):04d}" for i in range(200)]
    def do_pdp(path):
        st, ms, data, err = client.request("GET", path)
        code = data.get("code") if isinstance(data, dict) else None
        return {"status": st, "ms": ms, "code": code, "err": err}
    s1, _ = run_scenario("S1_pdp_bff_c20", s1_tasks, 20, do_pdp)

    # S2: Cart Read Burst (90 reqs @ c=16 across 18 authenticated buyers -> gateway-auth + Cart + Product gRPC)
    print("[bench] S2: Cart Read Burst (90 reqs @ c=16)...")
    s2_tasks = [users[i % len(users)] for i in range(90)]
    def do_cart(u):
        st, ms, data, err = client.request("GET", "/api/v1/carts/mine", headers={"Authorization": f"Bearer {u['token']}"})
        code = data.get("code") if isinstance(data, dict) else None
        return {"status": st, "ms": ms, "code": code, "err": err}
    s2, _ = run_scenario("S2_cart_mine_c16", s2_tasks, 16, do_cart)

    # S3a: Checkout Preview Burst c=16 (72 reqs, 50% with voucher)
    print("[bench] S3a: Checkout Preview Burst (72 reqs @ c=16, 50% voucher)...")
    s3a_tasks = [
        {"u": users[i % len(users)], "idem": str(uuid.uuid4()), "promo": promo_id if i % 2 == 0 else None}
        for i in range(72)
    ]
    def do_preview(t):
        u = t["u"]
        body = {"delivery_address_id": u["address_id"]}
        if t["promo"]:
            body["promotion_id"] = t["promo"]
        st, ms, data, err = client.request(
            "POST",
            "/api/v1/checkout/preview",
            headers={"Authorization": f"Bearer {u['token']}", "Idempotency-Key": t["idem"]},
            body=body,
        )
        code = data.get("code") if isinstance(data, dict) else None
        tok = data.get("checkout_token") if isinstance(data, dict) else None
        return {"status": st, "ms": ms, "code": code, "err": err, "token": tok, "task": t}
    s3a, s3a_rows = run_scenario("S3a_checkout_preview_c16", s3a_tasks, 16, do_preview)

    # S3b: Checkout Preview Heavy Burst c=24 (48 reqs, 50% with voucher — stresses bulkhead/concurrency!)
    print("[bench] S3b: Checkout Preview Heavy Burst (48 reqs @ c=24, 50% voucher)...")
    s3b_tasks = [
        {"u": users[i % len(users)], "idem": str(uuid.uuid4()), "promo": promo_id if i % 2 == 0 else None}
        for i in range(48)
    ]
    s3b, s3b_rows = run_scenario("S3b_checkout_preview_c24", s3b_tasks, 24, do_preview)

    # S4: Checkout Preview Idempotent Replay Burst (54 reqs @ c=16 reusing successful idempotency keys)
    print("[bench] S4: Checkout Preview Idempotent Replay (54 reqs @ c=16)...")
    ok_previews = [r for r in (s3a_rows + s3b_rows) if r["status"] == 200 and r.get("token")]
    if not ok_previews:
        s4 = {"name": "S4_preview_replay_c16", "requests": 0, "error": "no_successful_previews"}
    else:
        s4_tasks = [ok_previews[i % len(ok_previews)]["task"] for i in range(54)]
        s4, _ = run_scenario("S4_preview_replay_c16", s4_tasks, 16, do_preview)

    # S5: Voucher Options Burst (72 reqs @ c=16 using latest token per user -> Checkout + Promotion /voucher-options)
    print("[bench] S5: Voucher Options Burst (72 reqs @ c=16)...")
    latest_by_user = {}
    for r in ok_previews:
        latest_by_user[r["task"]["u"]["user_id"]] = (r["task"]["u"], r["token"])
    valid_pairs = list(latest_by_user.values())
    if not valid_pairs:
        s5 = {"name": "S5_voucher_options_c16", "requests": 0, "error": "no_valid_tokens"}
    else:
        s5_tasks = [valid_pairs[i % len(valid_pairs)] for i in range(72)]
        def do_vouchers(pair):
            u, tok = pair
            st, ms, data, err = client.request(
                "GET",
                f"/api/v1/checkout/previews/{tok}/voucher-options",
                headers={"Authorization": f"Bearer {u['token']}"},
            )
            code = data.get("code") if isinstance(data, dict) else None
            return {"status": st, "ms": ms, "code": code, "err": err}
        s5, _ = run_scenario("S5_voucher_options_c16", s5_tasks, 16, do_vouchers)

    pg_peak_conns = int(psql("postgres", "SELECT count(*) FROM pg_stat_activity;"))
    checkout_metrics = scrape_prom(8096, ["checkout_redis_failures_total", "checkout_dependency_calls_seconds_count"])
    pdp_metrics = scrape_prom(8093, ["pdp_dependency_calls_seconds_count"])

    report = {
        "tag": tag,
        "timestamp": time.strftime("%Y-%m-%dT%H:%M:%S"),
        "idle": idle,
        "pg_post_load_conns": pg_peak_conns,
        "scenarios": [s1, s2, s3a, s3b, s4, s5],
        "checkout_metrics": checkout_metrics,
        "pdp_metrics": pdp_metrics,
    }
    out_dir.mkdir(parents=True, exist_ok=True)
    out_path = out_dir / f"bench-{tag}.json"
    out_path.write_text(json.dumps(report, indent=2), encoding="utf-8")

    print("\n| Scenario | Reqs | c | OK 2xx | Err% | p50 (ms) | p95 (ms) | p99 (ms) | Max (ms) | RPS | Top Errors |")
    print("|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|")
    for s in report["scenarios"]:
        if "p50_ms" not in s:
            print(f"| {s['name']} | 0 | - | - | - | - | - | - | - | - | {s.get('error')} |")
            continue
        errs = ", ".join(f"{k}×{v}" for k, v in list(s["errors_breakdown"].items())[:3]) or "-"
        print(f"| {s['name']} | {s['requests']} | {s['concurrency']} | {s['ok_2xx']} | {s['error_rate_pct']}% | "
              f"{s['p50_ms']} | {s['p95_ms']} | {s['p99_ms']} | {s['max_ms']} | {s['rps']} | {errs} |")
    print(f"\nSaved report -> {out_path}")


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--seed", action="store_true")
    ap.add_argument("--run", action="store_true")
    ap.add_argument("--tag", default="run")
    ap.add_argument("--out-dir", default=str(Path(__file__).resolve().parent))
    args = ap.parse_args()
    if args.seed:
        seed_all()
    if args.run:
        run_benchmark(args.tag, Path(args.out_dir))
