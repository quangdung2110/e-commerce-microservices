#!/usr/bin/env bash
# Seeds long-tail review data for the browse CCU benchmark (docs/performance/browse-ccu-benchmark-plan.md).
#
#   scripts/ci/browse-ccu-seed-reviews.sh                  # ACTIVE products of product_service -> reviews in review_service
#   LIMIT=2000 scripts/ci/browse-ccu-seed-reviews.sh
#   IDS_FILE=ids.txt scripts/ci/browse-ccu-seed-reviews.sh # one product id per line instead of reading product_service
#
# Writes only rows whose order_id starts with 'bench-' (replaced on every run) and their aggregates. Review's own tables are
# written directly, so no events are published and Search/PDP caches are untouched. Do not point it at a shared stack whose
# review data matters to someone else without agreeing to the extra rows.
set -euo pipefail

REPO_ROOT="$(git rev-parse --show-toplevel)"
PG_CONTAINER="${PG_CONTAINER:-postgres}"
PG_USER="${PG_USER:-postgres}"
PRODUCT_DB="${PRODUCT_DB:-product_service}"
REVIEW_DB="${REVIEW_DB:-review_service}"
LIMIT="${LIMIT:-10000}"
IDS_FILE="${IDS_FILE:-}"
export MSYS_NO_PATHCONV=1

psql_in() { docker exec -i "$PG_CONTAINER" psql -U "$PG_USER" -d "$1" -v ON_ERROR_STOP=1 -At "${@:2}"; }

if [ -n "$IDS_FILE" ]; then
  ids="$(tr -d '\r' < "$IDS_FILE")"
else
  # Only the benchmark catalog (slug bench-p-*): reviews added to the real products would show up on the storefront.
  ids="$(psql_in "$PRODUCT_DB" -c "SELECT product_id FROM products WHERE status = 'ACTIVE' AND slug LIKE 'bench-p-%' ORDER BY slug LIMIT $LIMIT" | tr -d '\r')"
fi
[ -n "$ids" ] || { echo "no product ids" >&2; exit 1; }
count="$(printf '%s\n' "$ids" | wc -l | tr -d ' ')"
echo "seeding reviews for $count products into $REVIEW_DB on $PG_CONTAINER" >&2

{
  echo "CREATE TEMP TABLE seed_product (rank int, product_id text);"
  printf '%s\n' "$ids" | awk 'BEGIN { print "INSERT INTO seed_product VALUES" } { printf "%s(%d, '\''%s'\'')\n", (NR > 1 ? "," : ""), NR, $1 } END { print ";" }'
  cat "$REPO_ROOT/loadtest/browse-bench/seed-reviews.sql"
} | psql_in "$REVIEW_DB" -f -
