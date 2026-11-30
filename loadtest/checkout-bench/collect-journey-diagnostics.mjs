import fs from 'node:fs';
import path from 'node:path';
import {dir,dc} from './prepare.mjs';
const prefix=process.argv[2];if(!/^[A-Za-z0-9_-]+$/.test(prefix??''))throw Error('prefix required');
const sanitize=s=>s.replace(/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/gi,'[redacted-id]').replace(/eyJ[\w-]+\.eyJ[\w-]+\.[\w-]+/g,'[redacted-jwt]').replace(/pi_[\w-]+_secret_[\w-]+/g,'[redacted-secret]').slice(0,300);
const output=[];
for(const name of fs.readdirSync(path.join(dir,'results')).filter(n=>n.startsWith(prefix))){
 const root=path.join(dir,'results',name),phaseFile=path.join(root,'phases.json');
 if(!fs.existsSync(phaseFile)||(!process.argv.includes('--include-active')&&!fs.existsSync(path.join(root,'journey-summary.json'))))continue;
 const p=JSON.parse(fs.readFileSync(phaseFile));
 const counterFile=path.join(root,'server-counters-after.json'),drainFile=path.join(root,'drain.json');
 const closed=fs.existsSync(counterFile)?Date.parse(JSON.parse(fs.readFileSync(counterFile)).at):fs.existsSync(drainFile)?JSON.parse(fs.readFileSync(drainFile)).observedAt:p.injectionEnd+300000;
 const until=Math.min(Date.now(),closed);
 const raw=dc(['logs','--no-color','--since',new Date(p.rampStart).toISOString(),'--until',new Date(until).toISOString(),'checkout-service','order-service','inventory-service','payment-service','promotion-service','product-service']);
 const events=[];
 for(const line of raw.split('\n')){
  const at=line.indexOf('{');if(at<0)continue;
  let r;try{r=JSON.parse(line.slice(at));}catch{continue;}
  if(!/Redis failed|detached submission work failed|timeout|timed out|deadline|bulkhead|unavailable/i.test(r.message??''))continue;
  const stack=r.stack_trace??'';
  events.push({at:r['@timestamp'],service:r.service??r.appName,level:r.level,message:sanitize(r.message),causeClasses:[...stack.matchAll(/Caused by: ([A-Za-z0-9.$]+):/g)].map(m=>m[1]),redis200msTimeout:/redis/i.test(stack)&&/200ms|200 millisecond/.test(stack)});
 }
 const record={collectedAt:new Date().toISOString(),from:new Date(p.rampStart).toISOString(),until:new Date(until).toISOString(),events};
 fs.writeFileSync(path.join(root,'diagnostic-errors.json'),JSON.stringify(record,null,2));
 output.push({name,events:events.length,redis200msTimeouts:events.filter(e=>e.redis200msTimeout).length});
}
console.log(JSON.stringify(output));
