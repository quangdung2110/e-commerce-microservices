"""Create the canonical SKU indices on the isolated Kafka benchmark ES only."""
import sys
from datetime import datetime, timezone

sys.path.insert(0, "/repo/loadtest/search-bench")
from seed import build_categories, bulk, iso, load_schema, recreate, request, wait_for_es
import random

ES = "http://elasticsearch:9200"
SCHEMA = "/repo/java/services/search-service/src/main/resources/search/schema"
COUNT = int(sys.argv[1])
now = datetime.now(timezone.utc)
stamp = iso(now)
wait_for_es(ES)
_, indices = request("GET", f"{ES}/_cat/indices?format=json&h=index")
if indices:
    raise SystemExit("Seed requires an empty benchmark Elasticsearch")
recreate(ES, "products_v1", load_schema(SCHEMA, "products"), ["products", "products_write"])
recreate(ES, "categories_v1", load_schema(SCHEMA, "categories"), ["categories", "categories_write"])
categories, leaves = build_categories(random.Random(20261105), now)
bulk(ES, "categories_v1", [(d["category_id"], d) for d in categories])

for prefix in ("kb", "inv"):
    batch = []
    for i in range(COUNT):
        leaf = leaves[i % len(leaves)][0]
        sku, product = f"{prefix}-{i:05d}", f"{prefix}-p-{i:05d}"
        batch.append((sku, {
            "sku_id": sku, "sku_code": sku, "product_id": product, "product_slug": product,
            "category_id": leaf["category_id"], "category_slug": leaf["slug"], "category_name": leaf["name"],
            "category_ancestor_ids": leaf["ancestor_ids"], "category_slug_path": leaf["ancestor_slugs"],
            "name": f"Sản phẩm benchmark {product}", "description": "Dữ liệu tổng hợp của benchmark Kafka.",
            "thumbnail_storage_key": f"products/{product}/thumb.jpg",
            "product_status": "ACTIVE", "sku_status": "ACTIVE", "is_in_stock": False,
            "product_attribute_tokens": [], "variant_attribute_tokens": [], "filter_tokens": [],
            "base_price_vnd": 300000, "selling_price_vnd": 300000, "has_promotion": False,
            "product_rating_count": 0, "is_deleted": False, "updated_at": stamp,
            "catalog_indexed_at": stamp, "availability_observed_at": stamp,
            "availability_indexed_at": stamp, "indexed_at": stamp, "catalog_revision": 1,
            "availability_revision": 1,
        }))
        if len(batch) == 1000:
            bulk(ES, "products_v1", batch)
            batch.clear()
    if batch:
        bulk(ES, "products_v1", batch)
request("POST", f"{ES}/products_v1,categories_v1/_refresh")
print(f"Seeded {2*COUNT} synthetic SKU/product documents across two distinct cohorts")
