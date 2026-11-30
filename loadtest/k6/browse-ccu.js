// Concurrent-user (CCU) step test of the anonymous browse path: list/search products -> open a product -> read its reviews.
// Plan, success criteria and how to read the result: docs/performance/browse-ccu-benchmark-plan.md
//
//   scripts/ci/browse-ccu-bench.sh                       # preflight, resource sampler, k6, report
//
// Closed model on purpose: one VU is one user who thinks between actions, so VUS == concurrent users and the request rate is
// whatever those users generate (about 0.25-0.3 request/s per user with the default think time). A slow system therefore
// slows the users down instead of being hit harder: read the verdict from latency, errors and degraded pages, not from RPS.
//
// VUs climb in steps (STEPS). Each step has a ramp (not measured) and a hold (measured after MEASURE_SKIP). Every measured
// sample carries its step as a tag, so the end-of-test summary can say which step still met the SLO and which was the
// first to break, and why. A step whose error rate passes ABORT_ERR is aborted together with the rest of the test.
//
// MODE=api   (default)  search -> product-detail-bff -> review-service as JSON. Defaults hit the services directly on the
//                       compose network, because the gateway rate-limits one client address (rate-limit-default, 100 req/s,
//                       burst 200 per X-Real-Ip) and a single load generator is one address.
//                       BASE_URL=http://api-gateway:80 sends everything through the gateway instead (expect 429).
// MODE=web              the Next.js pages a browser gets (/search, /products/{slug}, /products/{slug}/reviews), server-rendered
//                       by the frontend, which calls the gateway on its own. Run k6 on the ecommerce-edge network.
//                       The frontend names the caller by its TCP peer, so all users share k6's address and the gateway limit.
//
// Environment (defaults in brackets):
//   STEPS [100,250,500,1000,1500,2000,3000]  concurrent users per step      STEP_HOLD [60]  seconds measured per step
//   RAMP [20] seconds to climb to a step      WARMUP [30] seconds at WARM_VUS before step 1 (JIT, caches, ES)   WARM_VUS [30]
//   MEASURE_SKIP [10] seconds of each hold ignored     THINK_MIN [2] THINK_MAX [6] seconds between user actions
//   P_PAGE2 [0.4] page 2 of results      DETAILS_MIN [1] DETAILS_MAX [3] products opened per session
//   P_FROM_LISTING [0.6] open a product from the page just shown, otherwise by popularity (Zipf over the slug pool)
//   P_REVIEWS [0.5] open the reviews of the product      P_REVIEW_PAGE2 [0.3] page 2 of reviews      ZIPF_S [1.0]
//   P95_MS [800] P99_MS [1500] ERR_MAX [0.01] DEGRADED_MAX [0.01]   SLO of a step      ABORT_ERR [0.3]
//   REQ_TIMEOUT [5s]   SEARCH_URL PDP_URL REVIEW_URL BASE_URL WEB_URL   targets
//   SLUGS_FILE / CATEGORIES_FILE   one value per line (written by the runner); when absent they are discovered in setup()
//   OUT [/out/browse-ccu-summary.json]
import http from 'k6/http';
import exec from 'k6/execution';
import { sleep } from 'k6';
import { SharedArray } from 'k6/data';
import { Counter, Rate, Trend } from 'k6/metrics';

const num = (name, fallback) => (__ENV[name] === undefined || __ENV[name] === '' ? fallback : parseFloat(__ENV[name]));
const MODE = __ENV.MODE || 'api';
const BASE_URL = __ENV.BASE_URL || '';
const SEARCH_URL = __ENV.SEARCH_URL || BASE_URL || 'http://search-service:8080';
const PDP_URL = __ENV.PDP_URL || BASE_URL || 'http://product-detail-bff:8080';
const REVIEW_URL = __ENV.REVIEW_URL || BASE_URL || 'http://review-service:8080';
const WEB_URL = __ENV.WEB_URL || 'http://frontend:3000';
const OUT = __ENV.OUT || '/out/browse-ccu-summary.json';
const REQ_TIMEOUT = __ENV.REQ_TIMEOUT || '5s';

const LEVELS = [...new Set((__ENV.STEPS || '100,250,500,1000,1500,2000,3000').split(',').map((s) => parseInt(s.trim(), 10)).filter((n) => n > 0))]
  .sort((a, b) => a - b);
const HOLD = num('STEP_HOLD', 60);
const RAMP = num('RAMP', 20);
const WARMUP = num('WARMUP', 30);
const WARM_VUS = Math.min(num('WARM_VUS', 30), LEVELS[0]);
const SKIP = num('MEASURE_SKIP', 10);
const THINK_MIN = num('THINK_MIN', 2);
const THINK_MAX = num('THINK_MAX', 6);
const P_PAGE2 = num('P_PAGE2', 0.4);
const DETAILS_MIN = num('DETAILS_MIN', 1);
const DETAILS_MAX = num('DETAILS_MAX', 3);
const P_FROM_LISTING = num('P_FROM_LISTING', 0.6);
const P_REVIEWS = num('P_REVIEWS', 0.5);
const P_REVIEW_PAGE2 = num('P_REVIEW_PAGE2', 0.3);
const ZIPF_S = num('ZIPF_S', 1.0);
const SLO = { p95: num('P95_MS', 800), p99: num('P99_MS', 1500), err: num('ERR_MAX', 0.01), degraded: num('DEGRADED_MAX', 0.01) };
const ABORT_ERR = num('ABORT_ERR', 0.3);

const KINDS = ['search', 'detail', 'reviews', 'aggregate'];
const lat = new Trend('lat', true);          // tags: step, kind
const reqs = new Counter('reqs');            // tags: step, kind
const errs = new Counter('errs');            // status 0 (timeout/reset), 5xx, or a 200 that is not the page asked for
const throttled = new Counter('throttled');  // 429: the gateway limiter, not a service limit
const degraded = new Counter('degraded');    // product page served without its review or inventory section
const sessions = new Counter('sessions');    // tags: step; finished user sessions
const badSessions = new Counter('bad_sessions');
const errAll = new Rate('err_all');          // tags: step; drives the abort threshold

// Stage plan and the measured windows (seconds since the scenario started).
const stages = [];
const windows = [];
let cursorSec = 0;
const stage = (seconds, target) => { stages.push({ duration: `${Math.round(seconds)}s`, target }); cursorSec += seconds; };
stage(RAMP, WARM_VUS);
stage(WARMUP, WARM_VUS);
for (const level of LEVELS) {
  stage(RAMP, level);
  const from = cursorSec + SKIP;
  stage(HOLD, level);
  windows.push({ level, from, to: cursorSec });
}
stage(1, 0);

const thresholds = {};
for (const w of LEVELS) {
  for (const kind of KINDS) {
    // Empty thresholds only make k6 keep these sub-metrics, which handleSummary reads.
    thresholds[`lat{step:${w},kind:${kind}}`] = [];
    thresholds[`reqs{step:${w},kind:${kind}}`] = [];
    thresholds[`errs{step:${w},kind:${kind}}`] = [];
  }
  thresholds[`throttled{step:${w}}`] = [];
  thresholds[`degraded{step:${w}}`] = [];
  thresholds[`sessions{step:${w}}`] = [];
  thresholds[`bad_sessions{step:${w}}`] = [];
  thresholds[`err_all{step:${w}}`] = [{ threshold: `rate<${ABORT_ERR}`, abortOnFail: true, delayAbortEval: '10s' }];
}

export const options = {
  scenarios: {
    ccu: { executor: 'ramping-vus', startVUs: 0, stages, gracefulRampDown: '0s', gracefulStop: '30s' },
  },
  thresholds,
  summaryTrendStats: ['avg', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  noConnectionReuse: false,
  userAgent: 'browse-ccu/1.0',
};

const slugsFile = __ENV.SLUGS_FILE ? new SharedArray('slugs', () => open(__ENV.SLUGS_FILE).split('\n').map((s) => s.trim()).filter(Boolean)) : null;
const categoriesFile = __ENV.CATEGORIES_FILE ? new SharedArray('categories', () => open(__ENV.CATEGORIES_FILE).split('\n').map((s) => s.trim()).filter(Boolean)) : null;
const QUERIES = ['dien thoai', 'laptop', 'tai nghe', 'ao', 'giay', 'may tinh', 'sach', 'dong ho', 'san pham', 'ban phim'];

// Without the files, the catalog is walked through Search itself (needs SEARCH_URL reachable from k6).
export function setup() {
  if (slugsFile && slugsFile.length > 0) return { slugs: null, categories: null };
  const slugs = [];
  let cursor = null;
  for (let page = 0; page < 40 && slugs.length < 2000; page++) {
    const res = http.get(`${SEARCH_URL}/api/v2/search/products?size=100${cursor ? `&cursor=${encodeURIComponent(cursor)}` : ''}`);
    if (res.status !== 200) break;
    const body = res.json();
    for (const item of body.items) slugs.push(item.product_slug);
    cursor = body.next_cursor;
    if (!cursor) break;
  }
  if (slugs.length === 0) throw new Error('no product slugs: start the catalog or pass SLUGS_FILE');
  const categories = [];
  const tree = http.get(`${SEARCH_URL}/api/v2/search/categories`);
  if (tree.status === 200) {
    const walk = (nodes) => nodes.forEach((n) => { if (n.children.length === 0 && n.product_count > 0) categories.push(n.slug); walk(n.children); });
    walk(tree.json().categories);
  }
  return { slugs, categories: categories.slice(0, 60) };
}

// Zipf over the pool: a head of hot products and a long tail. The CDF is built once per VU.
let zipf = null;
function zipfPick(n) {
  if (!zipf || zipf.length !== n) {
    zipf = new Float64Array(n);
    let total = 0;
    for (let i = 0; i < n; i++) { total += 1 / Math.pow(i + 1, ZIPF_S); zipf[i] = total; }
    for (let i = 0; i < n; i++) zipf[i] /= total;
  }
  const u = Math.random();
  let lo = 0;
  let hi = n - 1;
  while (lo < hi) { const mid = (lo + hi) >> 1; if (zipf[mid] < u) lo = mid + 1; else hi = mid; }
  return lo;
}

function currentStep() {
  const t = (Date.now() - exec.scenario.startTime) / 1000;
  for (const w of windows) if (t >= w.from && t < w.to) return String(w.level);
  return null;
}
const think = () => sleep(THINK_MIN + Math.random() * (THINK_MAX - THINK_MIN));
const between = (lo, hi) => lo + Math.floor(Math.random() * (hi - lo + 1));
const pick = (list) => list[Math.floor(Math.random() * list.length)];

// Records one answer; `valid` says whether a 200 is really the page asked for. Returns whether the call counts as good.
function record(step, kind, res, valid) {
  const good = res.status === 200 && valid;
  if (step === null) return good;
  const tags = { step, kind };
  lat.add(res.timings.duration, tags);
  reqs.add(1, tags);
  if (res.status === 429) {
    throttled.add(1, { step });
  } else {
    if (!good) errs.add(1, tags);
    errAll.add(!good, { step });
  }
  return good;
}

function get(url, kind) {
  return http.get(url, { tags: { name: kind, kind }, timeout: REQ_TIMEOUT });
}
const parse = (res) => { try { return res.json(); } catch (e) { return null; } };

function sessionApi(data) {
  const slugs = slugsFile || data.slugs;
  const categories = categoriesFile || data.categories || [];
  let ok = true;

  // 1. Browse: the landing list, a text search, or a category; sometimes the next page.
  const roll = Math.random();
  let query = 'size=20';
  if (roll < 0.4) query += `&q=${encodeURIComponent(pick(QUERIES))}`;
  else if (roll < 0.8 && categories.length > 0) query += `&category=${encodeURIComponent(pick(categories))}`;
  let res = get(`${SEARCH_URL}/api/v2/search/products?${query}`, 'search');
  let page = parse(res);
  ok = record(currentStep(), 'search', res, page !== null && Array.isArray(page.items)) && ok;
  let shown = page && page.items ? page.items.map((i) => i.product_slug) : [];
  think();
  if (page && page.next_cursor && Math.random() < P_PAGE2) {
    res = get(`${SEARCH_URL}/api/v2/search/products?${query}&cursor=${encodeURIComponent(page.next_cursor)}`, 'search');
    page = parse(res);
    ok = record(currentStep(), 'search', res, page !== null && Array.isArray(page.items)) && ok;
    if (page && page.items && page.items.length > 0) shown = page.items.map((i) => i.product_slug);
    think();
  }

  // 2. Open products; for some, read the reviews.
  const opened = between(DETAILS_MIN, DETAILS_MAX);
  for (let i = 0; i < opened; i++) {
    const slug = shown.length > 0 && Math.random() < P_FROM_LISTING ? pick(shown) : slugs[zipfPick(slugs.length)];
    res = get(`${PDP_URL}/api/v1/storefront/products/${encodeURIComponent(slug)}`, 'detail');
    const product = parse(res);
    const valid = product !== null && typeof product.product_id === 'string';
    const step = currentStep();
    ok = record(step, 'detail', res, valid) && ok;
    if (step !== null && res.status === 200 && valid) {
      const review = product.review_section ? product.review_section.status : 'AVAILABLE';
      const inventory = product.inventory_section ? product.inventory_section.status : 'AVAILABLE';
      if (review !== 'AVAILABLE' || inventory !== 'AVAILABLE') degraded.add(1, { step });
    }
    think();
    if (valid && Math.random() < P_REVIEWS) {
      // The reviews page asks for the list and the aggregate together.
      const id = encodeURIComponent(product.product_id);
      const [list, agg] = http.batch([
        ['GET', `${REVIEW_URL}/api/v1/reviews/products/${id}?limit=20`, null, { tags: { name: 'reviews', kind: 'reviews' }, timeout: REQ_TIMEOUT }],
        ['GET', `${REVIEW_URL}/api/v1/reviews/products/${id}/aggregate`, null, { tags: { name: 'aggregate', kind: 'aggregate' }, timeout: REQ_TIMEOUT }],
      ]);
      const reviews = parse(list);
      const at = currentStep();
      ok = record(at, 'reviews', list, reviews !== null && Array.isArray(reviews.items)) && ok;
      const aggregate = parse(agg);
      ok = record(at, 'aggregate', agg, aggregate !== null && typeof aggregate.total_reviews === 'number') && ok;
      think();
      if (reviews && reviews.next_cursor && Math.random() < P_REVIEW_PAGE2) {
        const next = get(`${REVIEW_URL}/api/v1/reviews/products/${id}?limit=20&cursor=${encodeURIComponent(reviews.next_cursor)}`, 'reviews');
        const nextPage = parse(next);
        ok = record(currentStep(), 'reviews', next, nextPage !== null && Array.isArray(nextPage.items)) && ok;
        think();
      }
    }
  }
  return ok;
}

// The server-rendered pages answer 200 even when a section failed, so success is judged by what the page contains.
const WEB_MARK = { detail: 'Đánh giá từ người mua', reviews: 'Về sản phẩm' };
function sessionWeb(data) {
  const slugs = slugsFile || data.slugs;
  const categories = categoriesFile || data.categories || [];
  let ok = true;
  const roll = Math.random();
  let query = '';
  if (roll < 0.4) query = `?q=${encodeURIComponent(pick(QUERIES))}`;
  else if (roll < 0.8 && categories.length > 0) query = `?category=${encodeURIComponent(pick(categories))}`;
  let res = get(`${WEB_URL}/search${query}`, 'search');
  ok = record(currentStep(), 'search', res, true) && ok;
  think();
  const opened = between(DETAILS_MIN, DETAILS_MAX);
  for (let i = 0; i < opened; i++) {
    const slug = encodeURIComponent(slugs[zipfPick(slugs.length)]);
    res = get(`${WEB_URL}/products/${slug}`, 'detail');
    const valid = typeof res.body === 'string' && res.body.includes(WEB_MARK.detail);
    const step = currentStep();
    ok = record(step, 'detail', res, valid) && ok;
    if (step !== null && valid && typeof res.body === 'string' && res.body.includes('Đánh giá đang tạm gián đoạn')) degraded.add(1, { step });
    think();
    if (Math.random() < P_REVIEWS) {
      res = get(`${WEB_URL}/products/${slug}/reviews`, 'reviews');
      ok = record(currentStep(), 'reviews', res, typeof res.body === 'string' && res.body.includes(WEB_MARK.reviews)) && ok;
      think();
    }
  }
  return ok;
}

// VU 1 prints the absolute measured windows once, so the runner can line its resource samples up with each step.
let announced = false;
function announceWindows() {
  announced = true;
  for (const w of windows) {
    console.log(`BROWSE_CCU_WINDOW level=${w.level} from_ms=${Math.round(exec.scenario.startTime + w.from * 1000)} to_ms=${Math.round(exec.scenario.startTime + w.to * 1000)}`);
  }
}

export default function (data) {
  if (!announced && exec.vu.idInTest === 1) announceWindows();
  const ok = MODE === 'web' ? sessionWeb(data) : sessionApi(data);
  const step = currentStep();
  if (step !== null) {
    sessions.add(1, { step });
    if (!ok) badSessions.add(1, { step });
  }
}

// ---- Verdict --------------------------------------------------------------------------------------------------------------

function indexMetrics(data) {
  const index = {};
  for (const [key, metric] of Object.entries(data.metrics)) {
    const m = key.match(/^([a-z_0-9]+)\{(.+)\}$/);
    if (!m) continue;
    const tags = {};
    for (const part of m[2].split(',')) { const [k, v] = part.split(':'); tags[k] = v; }
    index[`${m[1]}|${tags.step || ''}|${tags.kind || ''}`] = metric.values;
  }
  return index;
}

function judge(data) {
  const index = indexMetrics(data);
  const at = (name, step, kind = '') => index[`${name}|${step}|${kind}`] || {};
  const rows = [];
  for (const level of LEVELS) {
    const step = String(level);
    const row = { users: level, kinds: {}, violations: [] };
    let total = 0;
    let failed = 0;
    for (const kind of KINDS) {
      const count = at('reqs', step, kind).count || 0;
      const errors = at('errs', step, kind).count || 0;
      const l = at('lat', step, kind);
      row.kinds[kind] = { requests: count, errors, p50: l.med, p95: l['p(95)'], p99: l['p(99)'], max: l.max };
      total += count;
      failed += errors;
      if (count > 0 && l['p(95)'] > SLO.p95) row.violations.push(`${kind} p95 ${l['p(95)'].toFixed(0)} ms > ${SLO.p95}`);
      if (count > 0 && l['p(99)'] > SLO.p99) row.violations.push(`${kind} p99 ${l['p(99)'].toFixed(0)} ms > ${SLO.p99}`);
    }
    row.requests = total;
    row.rps = total / Math.max(1, HOLD - SKIP);    row.errors = failed;
    row.error_rate = total > 0 ? failed / total : 0;
    // The abort threshold stops the whole test early, so the hold did not last its full length and req/s is not comparable.
    row.aborted = row.error_rate >= ABORT_ERR;
    if (row.aborted) row.rps = null;
    row.throttled = at('throttled', step).count || 0;
    row.degraded = at('degraded', step).count || 0;
    const details = row.kinds.detail.requests;
    row.degraded_rate = details > 0 ? row.degraded / details : 0;
    row.sessions = at('sessions', step).count || 0;
    row.bad_sessions = at('bad_sessions', step).count || 0;
    if (total === 0) { row.verdict = 'NOT_REACHED'; rows.push(row); continue; }
    if (row.error_rate > SLO.err) row.violations.push(`error rate ${(row.error_rate * 100).toFixed(2)}% > ${SLO.err * 100}%`);
    if (row.degraded_rate > SLO.degraded) row.violations.push(`degraded product pages ${(row.degraded_rate * 100).toFixed(2)}% > ${SLO.degraded * 100}%`);
    if (row.throttled > 0) row.violations.push(`${row.throttled} x 429 (gateway limiter: the step measured the limiter, not the services)`);
    row.verdict = row.violations.length === 0 ? 'PASS' : 'FAIL';
    rows.push(row);
  }
  let sustained = 0;
  for (const row of rows) { if (row.verdict === 'PASS') sustained = row.users; else break; }
  const firstFail = rows.find((row) => row.verdict === 'FAIL');
  return { rows, sustained, firstFail };
}

export function handleSummary(data) {
  const { rows, sustained, firstFail } = judge(data);
  const fmt = (v) => (v === undefined ? '-' : v.toFixed(0));
  const lines = [
    `mode=${MODE} think=${THINK_MIN}-${THINK_MAX}s hold=${HOLD}s (measured ${HOLD - SKIP}s) SLO: p95<${SLO.p95}ms p99<${SLO.p99}ms err<${SLO.err * 100}% degraded<${SLO.degraded * 100}%`,
    'users  req/s   err%  degr%  429   search p95  detail p95  reviews p95  agg p95  verdict',
  ];
  for (const r of rows) {
    lines.push([
      String(r.users).padStart(5), (r.rps === null || r.rps === undefined ? '-' : r.rps.toFixed(0)).padStart(6), (r.error_rate * 100).toFixed(2).padStart(6), (r.degraded_rate * 100).toFixed(2).padStart(6),
      String(r.throttled).padStart(4), fmt(r.kinds.search.p95).padStart(11), fmt(r.kinds.detail.p95).padStart(11), fmt(r.kinds.reviews.p95).padStart(12),
      fmt(r.kinds.aggregate.p95).padStart(8), `  ${r.verdict}${r.violations.length ? `  (${r.violations.join('; ')})` : ''}`,
    ].join(' '));
  }
  lines.push(`max sustained users (every step up to it passed): ${sustained || 'none'}`);
  if (firstFail) lines.push(`first step that broke: ${firstFail.users} users: ${firstFail.violations.join('; ')}`);
  const summary = {
    mode: MODE, slo: SLO, think: [THINK_MIN, THINK_MAX], hold_seconds: HOLD, measure_skip_seconds: SKIP,
    targets: MODE === 'web' ? { web: WEB_URL } : { search: SEARCH_URL, pdp: PDP_URL, review: REVIEW_URL },
    max_sustained_users: sustained, first_failed_users: firstFail ? firstFail.users : null, steps: rows,
  };
  return { [OUT]: JSON.stringify(summary, null, 2), stdout: `${lines.join('\n')}\n` };
}
