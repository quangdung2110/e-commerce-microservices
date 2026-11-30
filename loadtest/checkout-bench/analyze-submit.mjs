import fs from 'node:fs';
import path from 'node:path';
import {dir} from './prepare.mjs';
const root=path.join(dir,'results'),suite=JSON.parse(fs.readFileSync(path.join(root,'submit-steady-20261024-s1-suite.json')));
if(!Object.hasOwn(suite,'threeRepeatValidated'))throw Error('Sustained suite has not completed');
const n=suite.threeRepeatValidated;
const finalFile=path.join(root,'submit-20261024-final-suite.json'),burst=fs.existsSync(finalFile)?JSON.parse(fs.readFileSync(finalFile)):null;
const runs=suite.results.filter(r=>r.target===n&&r.name.includes('-confirm-')).map(r=>{
 const folder=path.join(root,r.name),s=JSON.parse(fs.readFileSync(path.join(folder,'summary.json')));
 const rows=fs.readFileSync(path.join(folder,'sessions.jsonl'),'utf8').trim().split('\n').filter(Boolean).map(JSON.parse);
 const inWindow=rows.filter(row=>row.paidAt>=s.concurrency.windowStart&&row.paidAt<s.concurrency.windowEnd).length;
 return {...r,measurementStartedAt:s.measurementStartedAt,measurementFinishedAt:s.measurementFinishedAt,windowPaid:inWindow,windowPaidPerSecond:inWindow/(s.concurrency.windowMs/1000),requestSamples:s.httpLatencyMs.count,readyP95:s.readyMs.p95,submitToPaidP95:s.strict.submitToPaidMs.p95};
});
const output={at:new Date().toISOString(),sustainedObservedZeroErrorCCU:n,confirmationRuns:runs,totalConfirmationSessions:runs.reduce((n,r)=>n+r.started,0),totalConfirmationPaid:runs.reduce((n,r)=>n+r.paid,0),totalConfirmationSeconds:runs.reduce((n,r)=>n+r.measuredMs/1000,0),failedHigher:suite.results.filter(r=>r.target>n&&!r.pass),finalBurst:burst};
fs.writeFileSync(path.join(root,'submit-capacity-summary.json'),JSON.stringify(output,null,2));console.log(JSON.stringify(output,null,2));
