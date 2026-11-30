import test from 'node:test';
import assert from 'node:assert/strict';
import {gate} from './bench.mjs';

const healthy=()=>({config:{rate:100,seconds:90},steadyAckEps:100,schedulerLatenessMs:{p99:1},accountingPass:true,
  producerAckMs:{p99:20},drainMs:200,readers:[{steadyCompletions:8999}]});
const points=(lag=()=>5)=>Array.from({length:90},(_,i)=>({steady:true,acknowledged:(i+1)*100,readers:[{unique:(i+1)*100-lag(i)}]}));

test('a stable, fully reconciled transport run meets the transport gate',()=>{
  assert.equal(gate(healthy(),points()).pass,true);
});

test('broker ACK throughput cannot hide a growing reader backlog or late completions',()=>{
  const run=healthy();run.readers[0].steadyCompletions=8000;
  const result=gate(run,points(i=>i*10));
  assert.equal(result.checks.workload,true);
  assert.equal(result.checks.readerThroughput,false);
  assert.equal(result.checks.readerBacklog,false);
  assert.equal(result.pass,false);
});

test('missing telemetry and a failing tail latency cannot pass',()=>{
  const run=healthy();run.producerAckMs.p99=101;
  const result=gate(run,points().slice(0,20));
  assert.equal(result.checks.producerP99,false);
  assert.equal(result.checks.monitor,false);
  assert.equal(result.pass,false);
});

test('scheduled arrivals skipped inside the measurement window invalidate the offered-rate gate',()=>{
  const run=healthy();run.steadyMissed=1;
  const result=gate(run,points());
  assert.equal(result.checks.accounting,true);
  assert.equal(result.checks.workload,false);
  assert.equal(result.pass,false);
});
