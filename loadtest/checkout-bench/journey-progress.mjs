import fs from 'node:fs';
import path from 'node:path';
import {dir} from './prepare.mjs';
import {distribution} from './stats.mjs';
const prefix=process.argv[2];if(!/^[A-Za-z0-9_-]+$/.test(prefix??''))throw Error('suite prefix required');
const s=JSON.parse(fs.readFileSync(path.join(dir,'results',`${prefix}-suite.json`)));
const result={at:new Date().toISOString(),status:s.status,lastCompleted:s.results.at(-1),active:s.activeRun};
if(s.activeRun){
 const root=path.join(dir,'results',s.activeRun.name);
 if(fs.existsSync(path.join(root,'phases.json'))){
  const p=JSON.parse(fs.readFileSync(path.join(root,'phases.json'))),now=Date.now();
  result.phase=now<p.steadyStart?'ramp-and-settle':now<p.injectionEnd?'steady':'drain';
  result.steadySeconds=Math.round(Math.max(0,Math.min(now,p.injectionEnd)-p.steadyStart)/1000);
 }
 if(fs.existsSync(path.join(root,'sessions.jsonl'))){
  const rows=fs.readFileSync(path.join(root,'sessions.jsonl'),'utf8').trim().split('\n').filter(Boolean).map(JSON.parse);
  result.completed=rows.length;result.paid=rows.filter(r=>r.paidAt).length;
  result.failures=rows.filter(r=>r.outcome!=='paid').reduce((a,r)=>{a[r.outcome]=(a[r.outcome]??0)+1;return a;},{});
  if(fs.existsSync(path.join(root,'phases.json'))){
    const p=JSON.parse(fs.readFileSync(path.join(root,'phases.json'))),cohort=rows.filter(r=>r.startedAt>=p.steadyStart&&r.startedAt<p.injectionEnd&&r.paidAt);
    result.live={completedSteadyCohort:cohort.length,previewP95:distribution(cohort.map(r=>r.previewAt-r.startedAt)).p95,readyP95:distribution(cohort.map(r=>r.readyAt-r.submitAt)).p95,captureP95:distribution(cohort.filter(r=>r.captureAt).map(r=>r.paidAt-r.captureAt)).p95,machineP95:distribution(cohort.map(r=>r.paidAt-r.startedAt-r.thinkMs)).p95,note:'Incomplete cohort until every started session terminates; not a final gate.'};
  }
 }
 if(fs.existsSync(path.join(root,'backlog.jsonl'))){const a=fs.readFileSync(path.join(root,'backlog.jsonl'),'utf8').trim().split('\n').filter(Boolean);result.latestBacklog=JSON.parse(a.at(-1));}
 if(fs.existsSync(path.join(root,'requests.jsonl'))){
  const raw=fs.readFileSync(path.join(root,'requests.jsonl'),'utf8');
  const requests=raw.slice(0,raw.lastIndexOf('\n')+1).split('\n').filter(Boolean).map(JSON.parse);
  result.requestErrors=requests.filter(r=>r.status===0||r.status>=400||r.error).reduce((a,r)=>{const k=`${r.stage}:${r.status}`;a[k]=(a[k]??0)+1;return a;},{});
 }
}
if(s.confirmedCCU!==undefined)result.confirmedCCU=s.confirmedCCU;
console.log(JSON.stringify(result));
