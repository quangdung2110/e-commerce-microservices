#!/usr/bin/env python3
"""Create disposable buyer, admin and product fixtures for a clean kind rehearsal."""
import argparse
import base64
import json
from pathlib import Path
import re
import secrets
import subprocess
import sys
import time
from urllib.parse import urlsplit
import uuid

sys.path.insert(0, str(Path(__file__).resolve().parents[3] / "scripts/cd"))
from e2e import request


def seed(kube, gateway):
    def execute(namespace, pod, *arguments):
        return subprocess.check_output([*kube, "-n", namespace, "exec", pod, "--", *arguments],
                                       encoding="utf-8").strip()

    def sql(pod, database, statement):
        return execute("data", pod, "psql", "-U", "postgres", "-d", database, "-v", "ON_ERROR_STOP=1", "-Atq", "-c", statement)

    def account(role):
        email = f"kind-stripe-{role.lower()}-{uuid.uuid4().hex[:12]}@example.invalid"
        password = "Kind!" + secrets.token_urlsafe(29)
        request("POST", gateway + "/api/v1/auth/registrations",
                {"email": email, "password": password, "confirm_password": password})
        deadline = time.monotonic() + 120
        while time.monotonic() < deadline:
            keys = execute("data", "redis-0", "redis-cli", "--scan", "--pattern", "auth:delivery:*")
            for key in keys.splitlines():
                raw = execute("data", "redis-0", "redis-cli", "GET", key)
                if raw and email in raw:
                    otp = json.loads(raw)["template_data"]["otp"]
                    request("POST", gateway + "/api/v1/auth/email-verifications", {"email": email, "otp": otp})
                    user = uuid.UUID(sql("postgres-0", "auth_db",
                                         f"SELECT id FROM auth.accounts WHERE email_normalized='{email}'"))
                    if role == "ADMIN":
                        sql("postgres-0", "auth_db", f"""
                            INSERT INTO auth.account_roles(account_id,role_code)
                            VALUES('{user}','ADMIN') ON CONFLICT DO NOTHING""")
                    return email, password, user
            time.sleep(2)
        raise RuntimeError(f"Sandbox fixture email verification timed out for {role}")

    existing = subprocess.check_output([*kube, "-n", "ecommerce", "get", "secret", "kind-staging-e2e-fixtures",
                                        "--ignore-not-found", "-o", "name"], text=True)
    if existing.strip():
        print("Rehearsal fixtures are already present")
        return

    buyer, buyer_password, user = account("BUYER")
    admin, admin_password, _ = account("ADMIN")
    category, product, sku, warehouse, address = [uuid.uuid4() for _ in range(5)]
    slug = "stripe-kind-" + sku.hex
    sql("postgres-0", "product_service", f"""
        BEGIN;
        INSERT INTO categories(category_id,name,slug) VALUES('{category}','Stripe Kind Fixture','{slug}');
        INSERT INTO products(product_id,category_id,name,slug,description,attributes_json,status,catalog_revision)
        VALUES('{product}','{category}','Stripe Kind Fixture','{slug}','Synthetic sandbox item','{{}}','ACTIVE',1);
        INSERT INTO product_skus(sku_id,product_id,sku_code,base_price_vnd,selling_price_vnd,status,variant_attributes_json)
        VALUES('{sku}','{product}','{slug}',100000,100000,'ACTIVE','{{}}');
        COMMIT;""")
    sql("postgres-ops-0", "inventory_service", f"""
        BEGIN;
        INSERT INTO warehouse(warehouse_id,name,address,is_active,operational_state,fulfillment_priority,revision,created_at,updated_at)
        VALUES('{warehouse}','Stripe Kind Fixture','{{"line1":"1 Test Street","ward":"26734","district":"760","city":"79","country":"VN"}}',true,'NORMAL',1,1,now(),now());
        INSERT INTO stock_position(warehouse_id,sku_id,on_hand,available_to_sell,reserved,committed,quarantine,revision,updated_at)
        VALUES('{warehouse}','{sku}',5,5,0,0,0,1,now());
        COMMIT;""")
    sql("postgres-0", "user_service", f"""
        BEGIN;
        INSERT INTO "user".user_profiles(id,first_name,last_name) VALUES('{user}','Sandbox','Buyer') ON CONFLICT DO NOTHING;
        INSERT INTO "user".user_addresses(id,user_id,is_default,recipient_name,recipient_phone,address_line,province_code,district_code,ward_code)
        VALUES('{address}','{user}',true,'Sandbox Buyer','+84901234567','1 Test Street','79','760','26734');
        COMMIT;""")
    values = {"E2E_EMAIL": buyer, "E2E_PASSWORD": buyer_password, "E2E_ADMIN_EMAIL": admin,
              "E2E_ADMIN_PASSWORD": admin_password, "E2E_ADDRESS_ID": str(address), "E2E_SKU_ID": str(sku)}
    data = {key: base64.b64encode(value.encode()).decode() for key, value in values.items()}
    fixture = {"apiVersion": "v1", "kind": "Secret", "metadata": {"name": "kind-staging-e2e-fixtures",
               "namespace": "ecommerce"}, "data": data}
    subprocess.run([*kube, "create", "-f", "-"], input=json.dumps(fixture), text=True, check=True)
    print("Seeded dedicated staging buyer, admin, SKU, stock and address")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--kubeconfig", required=True)
    parser.add_argument("--context", required=True)
    parser.add_argument("--gateway", required=True)
    args = parser.parse_args()
    origin = urlsplit(args.gateway.rstrip("/"))
    if (not re.fullmatch(r"kind-ecommerce-rehearsal-[a-z0-9-]+", args.context)
            or origin.scheme != "http" or origin.hostname != "127.0.0.1"
            or origin.username or origin.path or origin.query or origin.fragment):
        parser.error("Fixtures require a rehearsal kind context and a loopback gateway URL")
    kube = ["kubectl", "--kubeconfig", args.kubeconfig, "--context", args.context]
    server = subprocess.check_output([*kube, "config", "view", "--minify", "-o",
                                      "jsonpath={.clusters[0].cluster.server}"], text=True)
    if urlsplit(server).hostname not in {"127.0.0.1", "localhost", "::1"}:
        parser.error("Kind API must listen on loopback")
    seed(kube, args.gateway.rstrip("/"))


if __name__ == "__main__":
    main()
