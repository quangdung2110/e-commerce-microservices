#!/usr/bin/env bash
# Concurrent-user step test of the browse path: products list -> product detail -> reviews
# (docs/performance/browse-ccu-benchmark-plan.md, k6 script loadtest/k6/browse-ccu.js).
#
#   scripts/ci/browse-ccu-bench.sh                                    # MODE=api: services directly, steps 100..3000 users
#   STEPS=200,400,800 STEP_HOLD=90 scripts/ci/browse-ccu-bench.sh
#   MODE=web scripts/ci/browse-ccu-bench.sh                           # the Next.js pages, through frontend and gateway
#   POD_CPUS="search-service=2 product-detail-bff=2 review-service=1.5 product-service=2 frontend=2" scripts/ci/browse-ccu-bench.sh
#
# What it does: checks the stack is up, holds real data and is idle; optionally caps container CPUs like pods (restored on
# exit); samples every container (docker stats) and the Windows host (paging, disk queue) while k6 runs in a container on the
# compose network; then writes the k6 verdict plus per-step peak CPU/memory of each container.
# Results: loadtest/browse-bench/results/<RUN_ID>/ (git-ignored). Read-only against the services; the only writes are the
# temporary CPU caps, which are restored.
set -euo pipefail

REPO_ROOT="$(git rev-parse --show-toplevel)"
MODE="${MODE:-api}"
NETWORK="${NETWORK:-ecommerce-network}"
EDGE_NETWORK="${EDGE_NETWORK:-ecommerce-edge}"
K6_IMAGE="${K6_IMAGE:-grafana/k6:0.54.0}"
K6_NAME=browse-ccu-k6
RUN_ID="${RUN_ID:-$(date +%Y%m%d-%H%M%S)-$MODE}"
OUT_DIR="$REPO_ROOT/loadtest/browse-bench/results/$RUN_ID"
SEARCH_HOST_URL="${SEARCH_HOST_URL:-http://127.0.0.1:8081}"
MIN_PRODUCTS="${MIN_PRODUCTS:-1000}"
MIN_REVIEWS="${MIN_REVIEWS:-10000}"
IDLE_CPU="${IDLE_CPU:-100}"        # sum of container CPU% above which the stack is not idle
PREFLIGHT="${PREFLIGHT:-1}"
POD_CPUS="${POD_CPUS:-}"           # "container=cpus ..." capped for the run, restored afterwards
export MSYS_NO_PATHCONV=1
host_path() { if command -v cygpath >/dev/null 2>&1; then cygpath -m "$1"; else printf '%s' "$1"; fi; }
die() { echo "browse-ccu-bench: $*" >&2; exit 1; }

mkdir -p "$OUT_DIR"
STATS_PID=""; HOST_SAMPLER=0; declare -a RESTORE=()

cleanup() {
  [ -n "$STATS_PID" ] && kill "$STATS_PID" 2>/dev/null || true
  touch "$OUT_DIR/.stop-host-sampler"
  docker rm -f "$K6_NAME" >/dev/null 2>&1 || true
  for entry in "${RESTORE[@]:-}"; do
    [ -n "$entry" ] || continue
    docker update --cpus "${entry#*=}" "${entry%%=*}" >/dev/null 2>&1 && echo "restored CPU cap of ${entry%%=*}" >&2 || true
  done
}
trap cleanup EXIT

# ---- 1. Preflight ----------------------------------------------------------------------------------------------------------
required="search-service product-detail-bff review-service product-service inventory-service elasticsearch postgres"
[ "$MODE" = web ] && required="$required frontend api-gateway"
if [ "$PREFLIGHT" = 1 ]; then
  for c in $required; do
    state="$(docker inspect -f '{{.State.Status}} {{if .State.Health}}{{.State.Health.Status}}{{end}}' "$c" 2>/dev/null)" || die "container $c not found"
    case "$state" in "running healthy"|"running ") ;; *) die "$c is '$state'";; esac
  done

  products="$(curl -fsS "$SEARCH_HOST_URL/api/v2/search/products?size=1" | grep -o '"total_products":[0-9]*' | cut -d: -f2)" || die "Search not reachable on $SEARCH_HOST_URL"
  [ "${products:-0}" -ge "$MIN_PRODUCTS" ] || die "Search serves ${products:-0} products (< $MIN_PRODUCTS): seed the catalog or set MIN_PRODUCTS. A tiny catalog is all cache hits and proves nothing."
  reviews="$(docker exec postgres psql -U postgres -d review_service -Atc "SELECT count(*) FROM review.reviews WHERE status = 'APPROVED'" | tr -d '\r')"
  [ "${reviews:-0}" -ge "$MIN_REVIEWS" ] || die "only ${reviews:-0} APPROVED reviews (< $MIN_REVIEWS): run scripts/ci/browse-ccu-seed-reviews.sh or set MIN_REVIEWS"

  busy="$(docker stats --no-stream --format '{{.CPUPerc}}' | tr -d '%\r' | awk '{ s += $1 } END { printf "%.0f", s }')"
  [ "${FORCE:-0}" = 1 ] || [ "$busy" -le "$IDLE_CPU" ] || die "stack is busy (sum of container CPU ${busy}% > $IDLE_CPU%); wait, or FORCE=1"
  echo "preflight ok: $products products, $reviews reviews, idle CPU sum ${busy}%" >&2
else
  products=NA; reviews=NA
fi

# ---- 2. Optional pod-like CPU caps ------------------------------------------------------------------------------------------
for pair in $POD_CPUS; do
  name="${pair%%=*}"; cpus="${pair#*=}"
  nano="$(docker inspect -f '{{.HostConfig.NanoCpus}}' "$name")" || die "container $name not found (POD_CPUS)"
  # `docker update --cpus 0` does not clear a cap (NanoCPUs can only be set to a non-zero value), so an uncapped container is
  # restored to all CPUs of the Docker VM, which is the same thing.
  if [ "$nano" = 0 ]; then prior="$(docker info --format '{{.NCPU}}')"; else prior="$(awk -v n="$nano" 'BEGIN { printf "%g", n / 1e9 }')"; fi
  RESTORE+=("$name=$prior")
  docker update --cpus "$cpus" "$name" >/dev/null
  echo "capped $name at $cpus CPU" >&2
done

# ---- 3. Record the run ------------------------------------------------------------------------------------------------------
{
  echo "run_id=$RUN_ID mode=$MODE date=$(date -Iseconds)"
  echo "git_head=$(git -C "$REPO_ROOT" rev-parse --short HEAD) dirty_files=$(git -C "$REPO_ROOT" status --porcelain | wc -l)"
  echo "products=$products reviews=$reviews pod_cpus='${POD_CPUS}'"
  echo "docker: $(docker info --format '{{.NCPU}} CPUs, {{.MemTotal}} bytes')"
  for c in search-service product-detail-bff review-service product-service inventory-service frontend api-gateway; do
    docker image inspect "$(docker inspect -f '{{.Image}}' "$c" 2>/dev/null)" --format "image_$c={{.Id}} created={{.Created}}" 2>/dev/null || true
  done
  env | grep -E '^(STEPS|STEP_HOLD|RAMP|WARMUP|WARM_VUS|MEASURE_SKIP|THINK_MIN|THINK_MAX|P_[A-Z0-9_]+|DETAILS_MIN|DETAILS_MAX|ZIPF_S|ERR_MAX|DEGRADED_MAX|ABORT_ERR|REQ_TIMEOUT|BASE_URL|SEARCH_URL|PDP_URL|REVIEW_URL|WEB_URL)=' | sort || true
} > "$OUT_DIR/meta.txt"

# ---- 4. Samplers ------------------------------------------------------------------------------------------------------------
(while :; do
  docker stats --no-stream --format '{{.Name}},{{.CPUPerc}},{{.MemUsage}}' 2>/dev/null | tr -d '%\r' | awk -v t="$(date +%s)" -F, '{ print t "," $0 }' >> "$OUT_DIR/stats.csv"
  sleep 2
done) &
STATS_PID=$!
if command -v powershell.exe >/dev/null 2>&1; then
  powershell.exe -NoProfile -ExecutionPolicy Bypass -File "$(host_path "$REPO_ROOT/loadtest/browse-bench/host-sampler.ps1")" \
    -OutFile "$(host_path "$OUT_DIR/host.csv")" -StopFile "$(host_path "$OUT_DIR/.stop-host-sampler")" >/dev/null 2>&1 &
  HOST_SAMPLER=1
fi

# ---- 5. k6 ------------------------------------------------------------------------------------------------------------------
docker rm -f "$K6_NAME" >/dev/null 2>&1 || true
env_args=()
for name in MODE STEPS STEP_HOLD RAMP WARMUP WARM_VUS MEASURE_SKIP THINK_MIN THINK_MAX P_PAGE2 DETAILS_MIN DETAILS_MAX P_FROM_LISTING \
            P_REVIEWS P_REVIEW_PAGE2 ZIPF_S P95_MS P99_MS ERR_MAX DEGRADED_MAX ABORT_ERR REQ_TIMEOUT BASE_URL SEARCH_URL PDP_URL REVIEW_URL WEB_URL; do
  [ -n "${!name:-}" ] && env_args+=(-e "$name=${!name}")
done
docker create --name "$K6_NAME" --network "$NETWORK" -e MODE="$MODE" "${env_args[@]}" -e OUT=/out/browse-ccu-summary.json \
  -v "$(host_path "$REPO_ROOT/loadtest/k6"):/scripts:ro" -v "$(host_path "$OUT_DIR"):/out" \
  "$K6_IMAGE" run --quiet /scripts/browse-ccu.js >/dev/null
# The frontend is only on the edge network; k6 also needs the compose network to discover slugs from Search in setup().
[ "$MODE" = web ] && docker network connect "$EDGE_NETWORK" "$K6_NAME"

echo "k6 running (MODE=$MODE, steps ${STEPS:-100,250,500,1000,1500,2000,3000}); results in $OUT_DIR" >&2
set +e
docker start -a "$K6_NAME" 2>&1 | tee "$OUT_DIR/k6.log"
k6_rc=${PIPESTATUS[0]}
set -e
sleep 3
kill "$STATS_PID" 2>/dev/null || true; STATS_PID=""
touch "$OUT_DIR/.stop-host-sampler"

# 0 = finished, 99 = a step passed the abort error rate (the verdict is still valid); anything else is a broken run.
case "$k6_rc" in 0|99) ;; *) die "k6 exited with $k6_rc; see $OUT_DIR/k6.log";; esac

# ---- 6. Per-step resources --------------------------------------------------------------------------------------------------
grep -o 'BROWSE_CCU_WINDOW level=[0-9]* from_ms=[0-9]* to_ms=[0-9]*' "$OUT_DIR/k6.log" | sort -u \
  | sed -E 's/BROWSE_CCU_WINDOW level=([0-9]+) from_ms=([0-9]+) to_ms=([0-9]+)/\1,\2,\3/' > "$OUT_DIR/windows.csv" || true
if [ -s "$OUT_DIR/windows.csv" ] && [ -s "$OUT_DIR/stats.csv" ]; then
  {
    printf 'users\tcontainer\tcpu_avg%%\tcpu_max%%\tmem_max_MiB\n'
    awk -F, '
      FNR == NR { n++; lv[n] = $1; from[n] = $2 / 1000; to[n] = $3 / 1000; next }
      { t = $1; name = $2; cpu = $3 + 0; v = $4; sub(/ .*/, "", v)
        if (v ~ /GiB$/) { sub(/GiB/, "", v); v *= 1024 } else if (v ~ /MiB$/) sub(/MiB/, "", v)
        else if (v ~ /KiB$/) { sub(/KiB/, "", v); v /= 1024 } else { sub(/B$/, "", v); v /= 1048576 }
        for (i = 1; i <= n; i++) if (t >= from[i] && t <= to[i]) {
          k = i SUBSEP name; c[k]++; s[k] += cpu; if (cpu > mx[k]) mx[k] = cpu; if (v + 0 > mm[k]) mm[k] = v + 0; names[name] = 1 } }
      END { for (i = 1; i <= n; i++) for (nm in names) { k = i SUBSEP nm
              if (c[k]) printf "%d\t%s\t%.0f\t%.0f\t%.0f\n", lv[i], nm, s[k] / c[k], mx[k], mm[k] } }' \
      "$OUT_DIR/windows.csv" "$OUT_DIR/stats.csv" | sort -t$'\t' -k1,1n -k4,4nr
  } > "$OUT_DIR/resources-per-step.tsv"
  if [ -s "$OUT_DIR/host.csv" ]; then
    {
      printf 'users\thost_pages_in_per_s_max\thost_disk_queue_max\thost_cpu_avg%%\n'
      awk -F, '
        FNR == NR { n++; lv[n] = $1; from[n] = $2 / 1000; to[n] = $3 / 1000; next }
        $2 == "NA" { next }
        { for (i = 1; i <= n; i++) if ($1 >= from[i] && $1 <= to[i]) { c[i]++; cpu[i] += $4
            if ($2 + 0 > pg[i]) pg[i] = $2 + 0; if ($3 + 0 > dq[i]) dq[i] = $3 + 0 } }
        END { for (i = 1; i <= n; i++) if (c[i]) printf "%d\t%.0f\t%.1f\t%.0f\n", lv[i], pg[i], dq[i], cpu[i] / c[i] }' \
        "$OUT_DIR/windows.csv" "$OUT_DIR/host.csv"
    } > "$OUT_DIR/host-per-step.tsv"
  fi
  echo >&2; echo "containers above 50% CPU in a measured window (full table: resources-per-step.tsv):" >&2
  awk -F'\t' 'NR == 1 || $4 >= 50' "$OUT_DIR/resources-per-step.tsv" >&2
  [ -f "$OUT_DIR/host-per-step.tsv" ] && { echo >&2; echo "host (Pages Input/sec above ~1000 or disk queue above ~10 means the host itself is stalling):" >&2; cat "$OUT_DIR/host-per-step.tsv" >&2; }
else
  echo "no windows or samples: the run ended before the first measured step" >&2
fi
echo >&2; echo "summary: $OUT_DIR/browse-ccu-summary.json" >&2
