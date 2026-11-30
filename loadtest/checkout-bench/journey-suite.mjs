import fs from 'node:fs';
import path from 'node:path';
import {execFileSync} from 'node:child_process';
import {dir} from './prepare.mjs';
const args=Object.fromEntries(process.argv.slice(2).map(x=>{const i=x.indexOf('=');return [x.slice(0,i),x.slice(i+1)];}));
const prefix=args.prefix,profile=args.profile??'journey',initial=Number(args.initial??5),maximum=Number(args.max??640);
const screenMs=Number(args.screen??300000),confirmMs=Number(args.confirm??1800000),rampMs=Number(args.ramp??60000),settleMs=Number(args.settle??120000);
if(!/^[A-Za-z0-9_-]+$/.test(prefix??'')||!['journey','machine'].includes(profile)||![initial,maximum,screenMs,confirmMs,rampMs,settleMs].every(Number.isInteger)||initial<1||maximum<initial||screenMs<1000||confirmMs<1000||rampMs<0||settleMs<0)throw Error('invalid suite args');
const catalog=path.join(dir,'results',`${prefix}-suite.json`);
const state=fs.existsSync(catalog)?JSON.parse(fs.readFileSync(catalog)):{prefix,profile,initial,maximum,screenMs,confirmMs,rampMs,settleMs,results:[],status:'SCREENING',createdAt:new Date().toISOString()};
if(['NEEDS_DIAGNOSIS','INVARIANT_FAILURE','UNRESOLVED_WORK'].includes(state.status))throw Error(`Suite ${state.status}; inspect evidence and use a fresh campaign prefix after correction`);
for(const key of ['profile','initial','maximum','screenMs','confirmMs','rampMs','settleMs'])if(state[key]!==({profile,initial,maximum,screenMs,confirmMs,rampMs,settleMs})[key])throw Error(`resume config mismatch: ${key}`);
const save=()=>fs.writeFileSync(catalog,JSON.stringify({...state,updatedAt:new Date().toISOString()},null,2));
function run(n,duration,label){
 const name=`${prefix}-${label}-${n}`,previous=state.results.find(r=>r.name===name);if(previous)return previous;
 const root=path.join(dir,'results',name),report=path.join(root,'journey-summary.json');
 // Journey minimum think time 25s: reserve >2x its theoretical completion count.
 // Machine minimum protocol polling can vary; keep at least one fresh fixture per slot/second.
 const count=Math.max(n*4,Math.ceil(n*((duration+rampMs+settleMs)/1000)/(profile==='journey'?12:1)));
 if(count>100000)throw Error('fixture pool >100000; split generator before proceeding');
 state.activeRun={name,target:n,durationMs:duration};save();console.log(JSON.stringify({event:'run_start',...state.activeRun,at:new Date().toISOString()}));
 if(!fs.existsSync(report)){
   if(fs.existsSync(root))throw Error(`Incomplete run ${name}: inspect evidence before resuming`);
   execFileSync(process.execPath,[path.join(dir,'container-run.mjs'),`name=${name}`,`count=${count}`,`concurrency=${n}`,`duration=${duration}`,`ramp=${rampMs}`,`settle=${settleMs}`,`profile=${profile}`,'promotion=half','ccu=true'],{stdio:'inherit'});
 }
 const r=JSON.parse(fs.readFileSync(report));
 const compact={name,target:n,durationMs:duration,verdict:r.verdict,pass:r.observedSloPass,zeroError:r.observedZeroErrorPass,sessions:r.steady.sessions,paid:r.steady.paid,coverage:r.steady.concurrency.fractionAt95PercentTarget,mean:r.steady.concurrency.timeWeightedMean,completionsPerSecond:r.steady.completionsPerSecond,preview:r.steady.previewMs,ready:r.steady.readyMs,machine:r.steady.machineMs,capture:r.steady.captureVisibleMs,postPayment:r.steady.postPaymentMs,failedChecks:Object.entries(r.steady.slo.checks).filter(([,v])=>!v).map(([k])=>k),requestErrors:r.steady.cohortRequestErrors,server5xx:r.allPhases.server.javaHttp5xx,invalid:r.invalid,drain:r.drain.passed,audit:r.audit.passed};
 state.results.push(compact);delete state.activeRun;save();console.log(JSON.stringify({event:'run_end',...compact}));
 if(r.invalid.length){state.status='NEEDS_DIAGNOSIS';save();throw Error(`Invalid measurement ${name}: ${r.invalid.join(',')}`);}
 // Financial/stock invariant failures are never cleaned up or tested through.
 const fatal=r.audit.issues.filter(i=>!['inventory not committed','promotion not confirmed','post-payment not converged'].includes(i.issue));
 if(fatal.length){state.status='INVARIANT_FAILURE';save();throw Error('Stop: financial/stock invariant failure');}
 if(r.audit.unresolved.length){state.status='UNRESOLVED_WORK';save();throw Error('Stop: unresolved work after drain; review before next run');}
 return compact;
}
let low=0,high=0,n=initial,probe=0;
while(true){
 const r=run(n,screenMs,`screen${++probe}`);
 if(r.pass){low=n;if(n>=maximum){state.status='LOWER_BOUND_ONLY';state.highestScreenPass=low;save();throw Error('No failing upper bound within configured maximum');}n=Math.min(maximum,n*2);}
 else{high=n;break;}
}
while(high-low>Math.max(1,Math.ceil(.05*low))){const mid=Math.floor((high+low)/2);if(run(mid,screenMs,`screen${++probe}`).pass)low=mid;else high=mid;}
state.highestScreenPass=low;state.firstScreenFail=high;state.status='CONFIRMING';save();
// Repeated outcomes can be non-monotonic on a shared host. Descend explicitly; preserve every failure.
let confirmed=0;
for(let candidate=low;candidate>=1;candidate=Math.max(0,candidate-Math.max(1,Math.floor(.05*candidate)))){
 const attempts=[];
 for(let repeat=1;repeat<=3;repeat++){const r=run(candidate,confirmMs,`confirm-r${repeat}`);attempts.push(r);if(!r.pass)break;}
 if(attempts.length===3&&attempts.every(r=>r.pass)){confirmed=candidate;break;}
}
state.confirmedCCU=confirmed;state.status='COMPLETE_OBSERVATION';
const confirmations=state.results.filter(r=>r.target===confirmed&&r.name.includes('-confirm-')&&r.durationMs===confirmMs);
state.confirmedSessions=confirmations.reduce((n,r)=>n+r.sessions,0);
state.confirmedZeroErrorCCU=confirmations.length===3&&confirmations.every(r=>r.zeroError)?confirmed:null;
state.successProbabilityCertified=false;
state.note='Three finite 30-minute runs per selected candidate; production/error-probability certification not claimed. No passing candidate means no CCU established under this gate.';
save();console.log(JSON.stringify({event:'suite_complete',confirmedCCU:confirmed,confirmedSessions:state.confirmedSessions,confirmedZeroErrorCCU:state.confirmedZeroErrorCCU}));
