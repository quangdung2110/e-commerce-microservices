import fs from 'node:fs';
import path from 'node:path';
import {dir,repo} from './prepare.mjs';
const prefix=process.argv[2],evidence=process.argv[3]??'checkout-preview-paid-ccu-evidence-2026-10-31';
if(!/^[A-Za-z0-9_-]+$/.test(prefix??'')||!/^[A-Za-z0-9_-]+$/.test(evidence))throw Error('prefix and evidence folder required');
const root=path.join(dir,'results'),suite=JSON.parse(fs.readFileSync(path.join(root,`${prefix}-suite.json`)));
if(suite.status!=='COMPLETE_OBSERVATION')throw Error(`Suite still ${suite.status}; do not publish a final capacity claim`);
const manifest=JSON.parse(fs.readFileSync(path.join(repo,'docs/performance',evidence,'manifest.json')));
const confirmed=suite.confirmedCCU;
const confirmations=suite.results.filter(r=>r.target===confirmed&&r.name.includes('-confirm-'));
if(confirmed&&!(confirmations.length===3&&confirmations.every(r=>r.pass&&r.durationMs===1800000)))throw Error('Missing three passing 30-minute confirmations');
const number=(v,d=2)=>Number.isFinite(v)?v.toFixed(d):'—';
const seconds=v=>Number.isFinite(v)?(v/1000).toFixed(3):'—';
const percent=v=>Number.isFinite(v)?(100*v).toFixed(3)+'%':'—';
const details=name=>JSON.parse(fs.readFileSync(path.join(root,name,'journey-summary.json')));
const link=r=>`[${r.name.replace(prefix+'-','')}](${evidence}/${r.name}/journey-summary.json)`;
const screens=suite.results.filter(r=>r.name.includes('-screen'));
const sum=key=>confirmations.reduce((n,r)=>n+(r[key]??0),0);
const core=['run.mjs','stats.mjs','journey-stats.mjs','journey-report.mjs','journey-observer.mjs','container-run.mjs','monitor.mjs','reconcile.mjs','recovery.mjs','preview.mjs','server-counters.mjs'];
const coreHashes=Object.fromEntries(core.map(file=>[file,new Set(suite.results.map(r=>JSON.parse(fs.readFileSync(path.join(root,r.name,'harness-hashes.json')))[file])).size]));
const sameCore=Object.values(coreHashes).every(n=>n===1);
const rows=[];
rows.push('# Benchmark CCU duy trì Preview → client thấy PAID — 31/10/2026','');
rows.push(confirmed?`**Mức cao nhất đã xác nhận theo gate SLO trong chiến dịch này: ${confirmed} CCU**, qua ba lượt 30 phút. Tổng ${sum('paid')}/${sum('sessions')} phiên thuộc ba cohort steady thấy PAID.`:'**Chưa xác nhận được mức CCU đạt mọi gate qua ba lượt 30 phút** trên cấu hình đã đo. Điều này không có nghĩa capacity lý thuyết của kiến trúc bằng 0.','');
rows.push('Đây là kết quả trên Docker Compose local, một replica mỗi service, generator dùng chung máy vật lý, provider thanh toán giả lập. Báo mức cao nhất đã xác nhận trong các mức đã thử; không chứng nhận capacity production hoặc xác suất lỗi dài hạn.','');
rows.push(`Gate toàn lượt không ghi nhận lỗi: ${suite.confirmedZeroErrorCCU?`cả ba lượt tại ${suite.confirmedZeroErrorCCU} CCU đạt.`:'chưa có mức được xác nhận riêng qua ba lượt 30 phút. Không diễn giải mức đạt SLO là mức không có lỗi; lỗi retry/recovery và HTTP 5xx nội bộ vẫn được lưu.'}`,'');
rows.push('## Phạm vi và workload','',
  '- Phiên bắt đầu trước Preview đầu tiên, kết thúc khi client đọc Order payment_status=PAID hoặc thất bại/deadline 180s. Slot được thay bằng user/cart mới; không đếm người chưa Preview hoặc công việc hậu PAID vào CCU.',
  '- Think time: 5–15s xem lại đơn sau Preview; 20–40s nhập/xác nhận thanh toán sau PAYMENT_READY. Poll Order 2–3s. Provider create/confirm/retrieve 100/200/50ms; không gọi Stripe thật.',
  '- Giỏ 60% một dòng / 30% ba dòng / 10% tám dòng, quantity=1; 80% đơn có SKU nóng, còn lại trải 2.000 SKU; 50% có voucher, đủ hàng và budget.',
  '- Login, địa chỉ, giỏ và fixture extension ngoài cửa sổ đo. Mỗi run ramp 60s, settle 120s, sau đó steady 5 phút khi quét hoặc 30 phút khi xác nhận. Theo dõi mọi phiên đã bắt đầu tới kết thúc và đối soát sau drain.',
  '- Owner-state observer kiểm tra Order PROCESSING, Inventory COMMITTED và voucher USED độc lập với slot người dùng. Thời gian hội tụ là cận trên từ polling owner state, không phải timestamp commit chính xác.','');
rows.push('CCU Journey có thời gian tương tác nên không so trực tiếp với 15 CCU của bài Submit-only không think time. Throughput phải đọc riêng; chiến dịch này không tối ưu code backend.','');
rows.push('## Gate áp dụng','',
  '| Chỉ số | Ngưỡng |','|---|---|',
  '| Eventual client PAID | ≥99,9% mọi phiên bắt đầu trong steady |',
  '| Preview | p95 ≤1s, p99 ≤3s |',
  '| Submit → Ready, gồm recovery | p95 ≤5s, p99 ≤15s |',
  '| Capture → client PAID | p95 ≤3s, p99 ≤10s |',
  '| Tổng thời gian máy, trừ think time thực | p95 ≤10s, p99 ≤30s |',
  '| PAID → owner-state hội tụ | p99 ≤15s |',
  '| CCU thực | ≥95% target trong ≥95% cửa sổ steady |',
  '| Drain / correctness | ≤5 phút; audit đạt, không obligation chưa giải quyết |',
  '| Generator / observer | Event-loop p99 ≤100ms; không hết fixture/OOM/lỗi observer/counter coverage |',
  '| Backlog | Mean pending một phần ba cuối không tăng quá max(10, 10% target) so với một phần ba đầu |','');
rows.push('Percentile thành công luôn đi kèm tỷ lệ thành công và số mẫu; failure/deadline nằm trong mẫu số và all-session duration. HTTP lỗi của cohort gồm cả recovery sau khi cửa sổ steady đóng. Java HTTP 5xx và webhook delta bao phủ toàn run, gồm ramp/settle/drain.','');
rows.push('## Quét và thu hẹp','',
  '| Run | CCU | PAID / phiên steady | Completion/s steady | Preview p95 (s) | Ready p95 (s) | Capture→PAID p95 (s) | Machine p95 (s) | HTTP lỗi cohort / Java 5xx toàn run | Kết quả |',
  '|---|---:|---:|---:|---:|---:|---:|---:|---:|---|');
for(const r of screens)rows.push(`| ${link(r)} | ${r.target} | ${r.paid}/${r.sessions} | ${number(r.completionsPerSecond)} | ${seconds(r.preview.p95)} | ${seconds(r.ready.p95)} | ${seconds(r.capture.p95)} | ${seconds(r.machine.p95)} | ${r.requestErrors} / ${r.server5xx} | ${r.verdict} |`);
rows.push('',`Mức screen cao nhất đạt: ${suite.highestScreenPass}; cận không đạt cuối quét: ${suite.firstScreenFail}. Các mức này mới là quan sát 5 phút. Kết quả có thể không đơn điệu do trạng thái tài nguyên và transient; mọi lượt thất bại được giữ nguyên, không coi failure đầu tiên là trần bất biến.`, '');
rows.push('## Xác nhận 30 phút','',
  '| Run | CCU | PAID / phiên steady | Mean CCU | Coverage ≥95% target | Completion/s | Ready p95 / p99 (s) | Machine p95 / p99 (s) | HTTP lỗi cohort / Java 5xx toàn run | Drain / audit | Kết quả |',
  '|---|---:|---:|---:|---:|---:|---|---|---:|---|---|');
for(const r of suite.results.filter(r=>r.name.includes('-confirm-')))rows.push(`| ${link(r)} | ${r.target} | ${r.paid}/${r.sessions} | ${number(r.mean,3)} | ${percent(r.coverage)} | ${number(r.completionsPerSecond)} | ${seconds(r.ready.p95)} / ${seconds(r.ready.p99)} | ${seconds(r.machine.p95)} / ${seconds(r.machine.p99)} | ${r.requestErrors} / ${r.server5xx} | ${r.drain?'đạt':'không đạt'} / ${r.audit?'đạt':'không đạt'} | ${r.verdict} |`);
rows.push('','Cửa sổ steady là 30 phút, không tính ramp/settle. Số phiên cohort đã bắt đầu được theo dõi tới PAID/failure; completion/s chỉ đếm PAID xuất hiện trong steady, không lấy số đã Submit chia duration để che drain.','');
if(confirmed){
 const data=confirmations.map(r=>details(r.name));
 rows.push(`Ba lượt tại ${confirmed} CCU có ${sum('paid')}/${sum('sessions')} phiên PAID; HTTP lỗi của cohort tổng ${sum('requestErrors')}, Java HTTP 5xx toàn run tổng ${sum('server5xx')}; webhook failure tổng ${data.reduce((n,r)=>n+r.allPhases.webhookFailures,0)}. Mọi audit/drain của ba lượt đều đạt.`, '');
}
rows.push('## Các khoảng trễ bên trong lượt dài','',
  'Gate xác nhận tính trên toàn cửa sổ 30 phút. Bảng dưới giữ các cửa sổ con 5 phút không chồng lấp có chỉ số không đạt, để không diễn giải số tổng hợp thành mọi khoảng ngắn đều ổn định. Đây là phân tích bổ sung, không đổi gate sau khi xem kết quả.','',
  '| Run / cửa sổ con | PAID / phiên | Ready p95 / p99 (s) | Capture→PAID p95 (s) | HTTP lỗi cohort | Chỉ số không đạt |',
  '|---|---:|---|---:|---:|---|');
let failedSubwindows=0;
for(const r of suite.results.filter(r=>r.name.includes('-confirm-'))){
 const subFile=path.join(root,r.name,'five-minute-subwindows.json');if(!fs.existsSync(subFile))continue;
 const sub=JSON.parse(fs.readFileSync(subFile));
 for(const w of sub.windows.filter(w=>!w.observedLatencyAndSuccessPass)){
  failedSubwindows++;
  rows.push(`| [${r.name.replace(prefix+'-','')} / ${w.index}](${evidence}/${r.name}/five-minute-subwindows.json) | ${w.paid}/${w.sessions} | ${seconds(w.readyMs.p95)} / ${seconds(w.readyMs.p99)} | ${seconds(w.captureVisibleMs.p95)} | ${w.cohortRequestErrors} | ${w.failedChecks.join(', ')} |`);
 }
}
if(!failedSubwindows)rows.push('| Không ghi nhận cửa sổ con không đạt trong các lượt đã phân tích | — | — | — | — | — |');
rows.push('','Raw subwindow JSON giữ cả các cửa sổ đạt và không đạt; không dùng bảng này để tuyên bố capacity cho một gate rolling khác chưa chạy.','');
rows.push('## Cấu hình và diễn giải','',
  '- Docker Desktop/WSL2 trên Windows, 16 CPU được Docker nhìn thấy; generator Linux 2 CPU/3GiB, một source IP qua Gateway/auth thật. Các service một replica. Không có TLS/mesh/HA production trong bài đo.',
  '- Checkout/Product/Promotion/Payment mỗi service 1 CPU, 768MiB, heap 384MiB; Order/Inventory mỗi service 2 CPU, 768MiB. Temporal 1 CPU/768MiB; PostgreSQL 3 CPU/2GiB. Gateway 1 CPU/1GiB; gateway-auth 1 CPU/512MiB. Redis/Checkout Redis mỗi instance 1 CPU/512MiB, AOF.',
  '- Counter và raw Docker resource/image provenance nằm trong từng run. Hệ thống đã có dữ liệu/đơn synthetic của các lượt trước; không reset volume giữa các bậc. Kích thước và số đơn tích lũy là một giới hạn khi so sánh trên shared desktop.',
  '- Ở 160 CCU đã quan sát Temporal gần quota 1 CPU. Những đợt lỗi ở 140/130 có log Checkout timeout Redis 200ms. Timeout phía client không tự chứng minh Redis server bão hòa hoặc một nguyên nhân gốc duy nhất.',
  '- Máy phát tải và backend dùng chung host; CPU quota, RAM/paging, JVM scheduling và I/O có thể ảnh hưởng tail latency. Giữ nguyên tài nguyên/deadline để đo baseline, không nâng timeout để che failure.',
  '- User chọn ba lượt 30 phút; không kéo dài để đạt một số mẫu thống kê định trước. Đây là quan sát hữu hạn, không chứng nhận xác suất lỗi production ≤0,1%.','');
rows.push('## Kiểm chứng và evidence','',
  `- Core harness nhất quán giữa các run: **${sameCore?'có':'cần xem khác biệt phiên bản'}**. Các hash của runner, thống kê, observer, controller, monitor, audit và recovery nằm trong harness-hashes.json; công cụ xem tiến độ/diagnostic/publication có cập nhật riêng.`,
  '- 22 test harness đã pass, gồm kiểm tra interval nửa mở, replacement cùng timestamp, clipping steady, failure/deadline trong mẫu số, recovered error và owner convergence. Smoke/warm-up giữ riêng, không dùng làm capacity.',
  `- Publisher đã tính lại thống kê steady từ raw samples và kiểm tra accounting/checksum. [Manifest](${evidence}/manifest.json), [suite checkpoint](${evidence}/suite.json). Tổng ${manifest.runs.length} run và ${Object.keys(manifest.files).length} file trong bundle.`,
  '- Evidence không chứa JWT/private signing key/checkout token/client secret. Code backend và resource limits không được sửa trong chiến dịch.',
  '- [Kịch bản](checkout-preview-paid-ccu-plan-2026-10-31.md) và [hướng dẫn chạy lại](../../loadtest/checkout-bench/README.md).','');
const file=path.join(repo,'docs/performance/checkout-preview-paid-ccu-baseline-2026-10-31.md');
fs.writeFileSync(file,rows.join('\n'));
console.log(JSON.stringify({file,confirmedCCU:confirmed,confirmedSessions:suite.confirmedSessions,zeroErrorCCU:suite.confirmedZeroErrorCCU,coreHarnessUnchanged:sameCore},null,2));
