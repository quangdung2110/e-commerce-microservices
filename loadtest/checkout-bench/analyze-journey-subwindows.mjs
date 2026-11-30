import fs from 'node:fs';
import path from 'node:path';
import {dir} from './prepare.mjs';
import {journeySummary} from './journey-stats.mjs';
const prefix=process.argv[2];if(!/^[A-Za-z0-9_-]+$/.test(prefix??''))throw Error('prefix required');
const output=[];
for(const name of fs.readdirSync(path.join(dir,'results')).filter(n=>n.startsWith(prefix)&&n.includes('-confirm-'))){
 const root=path.join(dir,'results',name);if(!fs.existsSync(path.join(root,'journey-summary.json')))continue;
 const base=JSON.parse(fs.readFileSync(path.join(root,'summary.json'))),lines=n=>fs.readFileSync(path.join(root,n),'utf8').trim().split('\n').filter(Boolean).map(JSON.parse);
 const rows=lines('sessions.jsonl'),requests=lines('requests.jsonl'),convergence=JSON.parse(fs.readFileSync(path.join(root,'convergence.json')));
 const {from,to,target}=base.steadyWindow,windows=[];
 for(let at=from;at<to;at+=300000){
  const end=Math.min(at+300000,to),s=journeySummary(rows,requests,{from:at,to:end,target,convergence});
  windows.push({index:windows.length+1,from:new Date(at).toISOString(),to:new Date(end).toISOString(),sessions:s.sessions,paid:s.paid,readyMs:s.readyMs,captureVisibleMs:s.captureVisibleMs,machineMs:s.machineMs,cohortRequestErrors:s.cohortRequestErrors,observedLatencyAndSuccessPass:s.slo.observedLatencyAndSuccessPass,failedChecks:Object.entries(s.slo.checks).filter(([,v])=>!v).map(([k])=>k)});
 }
 const report={definition:'Non-overlapping five-minute steady-start subcohorts; informational, not a replacement for the predeclared 30-minute gate. Failures/deadlines retained; every cohort followed through drain.',target,windows};
 fs.writeFileSync(path.join(root,'five-minute-subwindows.json'),JSON.stringify(report,null,2));
 output.push({name,subwindows:windows.length,failedSubwindows:windows.filter(w=>!w.observedLatencyAndSuccessPass).length});
}
console.log(JSON.stringify(output));
