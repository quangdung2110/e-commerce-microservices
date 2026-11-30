import fs from 'node:fs';
import path from 'node:path';
import {dir} from './prepare.mjs';
import {journeySummary} from './journey-stats.mjs';
const name=process.argv[2];if(!/^[A-Za-z0-9_.-]+$/.test(name??''))throw Error('run name required');
const out=path.join(dir,'results',name),read=n=>JSON.parse(fs.readFileSync(path.join(out,n)));
const lines=n=>fs.readFileSync(path.join(out,n),'utf8').trim().split('\n').filter(Boolean).map(JSON.parse);
const base=read('summary.json'),rows=lines('sessions.jsonl'),requests=lines('requests.jsonl');
const steady=journeySummary(rows,requests,{...base.steadyWindow,convergence:read('convergence.json')});
const audit=read('reconciliation.json'),server=read('server-errors.json'),drain=read('drain.json');
const exit=read('generator-exit.json'),before=read('provider-before.json'),after=read('provider-after.json');
const webhookFailures=after.webhookFailure-before.webhookFailure;
const backlog=fs.existsSync(path.join(out,'backlog.jsonl'))?lines('backlog.jsonl').filter(r=>r.at>=base.steadyWindow.from&&r.at<base.steadyWindow.to):[];
const third=Math.max(1,Math.floor(backlog.length/3)),total=r=>r.preparing+r.dispatch+r.messages+r.post_payment;
const mean=a=>a.length?a.reduce((n,r)=>n+total(r),0)/a.length:null;
const firstMean=mean(backlog.slice(0,third)),lastMean=mean(backlog.slice(-third));
const backlogTrend={samples:backlog.length,firstThirdMean:firstMean,lastThirdMean:lastMean,tolerance:Math.max(10,base.concurrencyLimit*.1)};
backlogTrend.passed=backlog.length>=3&&lastMean<=firstMean+backlogTrend.tolerance;
const invalid=[];
if(base.fixtureExhausted)invalid.push('fixture_exhausted');
if(base.generator.eventLoopP99Ms>100)invalid.push('generator_event_loop');
if(exit.OOMKilled||exit.ExitCode!==0)invalid.push('generator_exit');
if(!server.valid)invalid.push('server_counter_coverage');
if(backlog.length<3&&base.durationMs>=60000&&!base.stoppedOnError)invalid.push('backlog_sample_coverage');
if(!fs.existsSync(path.join(out,'observer-finished.json')))invalid.push('observer_incomplete');
if(fs.existsSync(path.join(out,'convergence-errors.jsonl')))invalid.push('convergence_observer_errors');
const result={name,profile:base.profile,target:base.concurrencyLimit,durationMs:base.durationMs,steady,
  generator:base.generator,allPhases:{sessions:base.sessions,paid:base.paid,server,webhookFailures},
  audit:{passed:audit.passed,exercised:audit.exercised,issues:audit.issues,unresolved:audit.unresolved},drain,backlogTrend,invalid,
  observedSloPass:invalid.length===0&&!base.stoppedOnError&&steady.slo.observedLatencyAndSuccessPass&&audit.passed&&drain.passed&&(base.durationMs<60000||backlogTrend.passed),
  observedZeroErrorPass:false,confirmationSampleCount:steady.sessions};
result.observedZeroErrorPass=result.observedSloPass&&steady.strictZeroErrors&&server.javaHttp5xx===0&&webhookFailures===0;
result.verdict=invalid.length?'INVALID':result.observedSloPass?'PASS':'FAIL';
fs.writeFileSync(path.join(out,'journey-summary.json'),JSON.stringify(result,null,2));
console.log(JSON.stringify({name,target:result.target,verdict:result.verdict,sessions:steady.sessions,paid:steady.paid,coverage:steady.concurrency.fractionAt95PercentTarget,completionPerSecond:steady.completionsPerSecond,latency:steady.slo.checks,invalid,zeroError:result.observedZeroErrorPass},null,2));
