import test from 'node:test';
import assert from 'node:assert/strict';
import {journeyOccupancy,journeySummary} from './journey-stats.mjs';

test('same-time replacements, clipping, and delayed convergence do not inflate CCU',()=>{
  const rows=[{startedAt:-10,paidAt:10,finishedAt:90},{startedAt:10,paidAt:30,finishedAt:100},{startedAt:40,finishedAt:50}];
  const s=journeyOccupancy(rows,0,20,1);
  assert.equal(s.peak,1);assert.equal(s.timeWeightedMean,1);assert.equal(s.fractionAtTarget,1);
  assert.equal(s.timeline.at(-1).active,0);
});
test('occupancy records idle gaps and failed sessions, not only paid users',()=>{
  const s=journeyOccupancy([{startedAt:0,finishedAt:5},{startedAt:10,paidAt:20}],0,20,1);
  assert.equal(s.timeWeightedMean,.75);assert.equal(s.fractionAt95PercentTarget,.75);assert.equal(s.p5,0);
});
test('steady cohort excludes warmup, keeps failures and includes recovery errors after window',()=>{
  const good={actor:1,startedAt:10,scheduledAt:10,previewAt:11,submitAt:11,readyAt:12,captureAt:13,paidAt:14,finishedAt:14,thinkMs:0,outcome:'paid'};
  const s=journeySummary([{...good,actor:0,startedAt:0},good,{actor:2,startedAt:15,scheduledAt:15,finishedAt:180015,outcome:'paid_timeout'}],
    [{actor:1,at:21,status:503,durationMs:1}],{from:10,to:20,target:1,convergence:[{actor:1,convergedAt:18}]});
  assert.equal(s.sessions,2);assert.equal(s.successRate,.5);assert.equal(s.allSessionDurationMs.p99,180000);
  assert.equal(s.cohortRequestErrors,1);assert.equal(s.httpErrors,0);assert.equal(s.strictZeroErrors,false);
  assert.equal(s.postPaymentMs.p99,4);assert.equal(s.slo.observedLatencyAndSuccessPass,false);
});
test('PROCESSING from client alone cannot pass owner convergence gate',()=>{
  const r={actor:0,startedAt:0,scheduledAt:0,previewAt:1,submitAt:1,readyAt:2,captureAt:3,paidAt:4,finishedAt:5,convergedAt:5,thinkMs:0,outcome:'paid'};
  const s=journeySummary([r],[],{from:0,to:10,target:1});
  assert.equal(s.postPaymentMs.count,0);assert.equal(s.unobservedConvergence,1);
});
