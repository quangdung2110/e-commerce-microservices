import fs from 'node:fs';
import path from 'node:path';
import {createHash} from 'node:crypto';
import {gzipSync,gunzipSync} from 'node:zlib';
import {dir,repo} from './prepare.mjs';
import {journeySummary} from './journey-stats.mjs';
const prefix=process.argv[2],folder=process.argv[3]??'checkout-preview-paid-ccu-evidence-2026-10-31';
if(!/^[A-Za-z0-9_-]+$/.test(prefix??'')||!/^[A-Za-z0-9_-]+$/.test(folder))throw Error('prefix and output folder required');
const destination=path.join(repo,'docs/performance',folder);
if(fs.existsSync(path.join(destination,'manifest.json')))throw Error('Published manifest exists; choose a fresh evidence folder');
const manifest={at:new Date().toISOString(),prefix,runs:[],files:{},notes:['Local shared-host envelope; synthetic payment provider.','Success probability is not certified by these finite observations.']};
const scan=raw=>{if(/-----BEGIN (?:RSA )?PRIVATE KEY-----|eyJ[A-Za-z0-9_-]+\.eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+|pi_[A-Za-z0-9_-]+_secret_[A-Za-z0-9_-]+|"checkout_token"\s*:/.test(raw))throw Error('Unexpected credential or checkout token in data evidence');};
const hash=b=>createHash('sha256').update(b).digest('hex');
function write(relative,raw,gzip=false,code=false){if(!code)scan(raw.toString());const bytes=gzip?gzipSync(raw,{level:9}):raw;const file=path.join(destination,relative);fs.mkdirSync(path.dirname(file),{recursive:true});fs.writeFileSync(file,bytes);manifest.files[relative]={bytes:bytes.length,sha256:hash(bytes)};}
const lines=(root,n)=>fs.readFileSync(path.join(root,n),'utf8').trim().split('\n').filter(Boolean).map(JSON.parse);
const scalar=['summary.json','journey-summary.json','config.json','phases.json','measurement-start.json','generator-finished.json','observer-finished.json','drain.json','convergence.json','server-counters-before.json','server-counters-after.json','server-errors.json','reconciliation.json','diagnostic-errors.json','redis-diagnostic.json','five-minute-subwindows.json','provider-before.json','provider-after.json','artifact-hashes.json','source-hashes.json','harness-hashes.json','container-provenance.json','docker-version.json','generator-container.json','generator-exit.json','fixture-pool.json','excluded-pilot.json','cleanup.json','git-head.txt'];
const samples=['sessions.jsonl','requests.jsonl','metrics.jsonl','docker-stats.jsonl','database.jsonl','backlog.jsonl','provider.jsonl','convergence-timeline.jsonl','convergence-errors.jsonl','host-samples.jsonl'];
for(const name of fs.readdirSync(path.join(dir,'results')).filter(n=>n.startsWith(prefix))){
 const root=path.join(dir,'results',name);if(!fs.existsSync(path.join(root,'journey-summary.json')))continue;
 const base=JSON.parse(fs.readFileSync(path.join(root,'summary.json'))),report=JSON.parse(fs.readFileSync(path.join(root,'journey-summary.json')));
 const rows=lines(root,'sessions.jsonl'),requests=lines(root,'requests.jsonl');
 if(rows.length!==base.sessions||rows.filter(r=>r.outcome==='paid').length!==base.paid||new Set(rows.map(r=>r.userId)).size!==rows.length||requests.length!==base.httpLatencyMs.count)throw Error(`Accounting mismatch ${name}`);
 const fresh=journeySummary(rows,requests,{...base.steadyWindow,convergence:JSON.parse(fs.readFileSync(path.join(root,'convergence.json')))});
 if(JSON.stringify(fresh)!==JSON.stringify(report.steady))throw Error(`Recomputed steady result mismatch ${name}`);
 manifest.runs.push({name,profile:base.profile,target:base.concurrencyLimit,steadySessions:report.steady.sessions,steadyPaid:report.steady.paid,verdict:report.verdict,classification:name.includes('warm')||name.includes('smoke')?'pilot-or-warmup':'capacity-measurement'});
 for(const n of scalar)if(fs.existsSync(path.join(root,n)))write(`${name}/${n}`,fs.readFileSync(path.join(root,n)));
 for(const n of samples)if(fs.existsSync(path.join(root,n)))write(`${name}/${n}.gz`,fs.readFileSync(path.join(root,n)),true);
 const orders=JSON.parse(fs.readFileSync(path.join(root,'durable-orders.json'))).map(({checkout_token,...r})=>r);
 write(`${name}/durable-orders.json.gz`,Buffer.from(JSON.stringify(orders)),true);
 for(const n of fs.readdirSync(root).filter(n=>/^drain-audit-\d+\.json$/.test(n)))write(`${name}/${n}`,fs.readFileSync(path.join(root,n)));
 const snapshot=Object.fromEntries(fs.readdirSync(path.join(root,'harness')).filter(n=>n.endsWith('.mjs')).map(n=>[n,fs.readFileSync(path.join(root,'harness',n),'utf8')]));
 write(`${name}/harness-snapshot.json.gz`,Buffer.from(JSON.stringify(snapshot)),true,true);
}
const suiteFile=path.join(dir,'results',`${prefix}-suite.json`);if(fs.existsSync(suiteFile))write('suite.json',fs.readFileSync(suiteFile));
for(const [relative,expected] of Object.entries(manifest.files)){const bytes=fs.readFileSync(path.join(destination,relative));if(bytes.length!==expected.bytes||hash(bytes)!==expected.sha256)throw Error(`Checksum mismatch ${relative}`);if(relative.endsWith('.gz'))gunzipSync(bytes);}
fs.mkdirSync(destination,{recursive:true});fs.writeFileSync(path.join(destination,'manifest.json'),JSON.stringify(manifest,null,2));
console.log(JSON.stringify({destination,runs:manifest.runs.length,files:Object.keys(manifest.files).length,accountingVerified:true,checksumsVerified:true,credentialsScanned:true},null,2));
