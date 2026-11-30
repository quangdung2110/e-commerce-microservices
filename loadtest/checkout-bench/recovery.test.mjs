import test from 'node:test';
import assert from 'node:assert/strict';
import { recoverSubmission } from './recovery.mjs';
test('ambiguous Submit is queried before same-token replay after confirmed absence',async()=>{const calls=[];const token='immutable-checkout-token';const result=await recoverSubmission({status:503},{expired:()=>false,pause:async()=>{},read:async()=>{calls.push('GET');return{status:404,data:{code:'SUBMISSION_NOT_FOUND'}};},replay:async()=>{calls.push(`POST:${token}`);return{status:201,data:{order_id:'1'}};}});assert.deepEqual(calls,['GET',`POST:${token}`]);assert.equal(result.data.order_id,'1');});
test('accepted pending work is polled without another Submit',async()=>{let reads=0;await recoverSubmission({status:202},{expired:()=>false,pause:async()=>{},read:async()=>++reads===1?{status:202}:{status:200,data:{order_id:'2'}},replay:async()=>{assert.fail('duplicate submit');}});assert.equal(reads,2);});
test('business terminal problem is preserved',async()=>{await assert.rejects(recoverSubmission({status:409,data:{code:'SKU_UNAVAILABLE'}},{expired:()=>false,pause:async()=>{},read:async()=>assert.fail(),replay:async()=>assert.fail()}),/SKU_UNAVAILABLE/);});
test('adaptive recovery honors the server minimum and caps its own backoff',async()=>{
  const delays=[];
  const replies=[
    {status:202,data:{state:'RESULT_UNKNOWN'},retryAfter:3},
    {status:503,retryAfter:2},
    {status:429,retryAfter:12},
    {status:202,data:{state:'PREPARING'},retryAfter:7},
    {status:200,data:{order_id:'7'}},
  ];
  await recoverSubmission({status:429,retryAfter:1},{
    adaptivePoll:true,expired:()=>false,pause:async delay=>delays.push(delay),
    read:async()=>replies.shift(),replay:async()=>assert.fail('duplicate submit'),
  });
  assert.deepEqual(delays,[2,4,8,12,7]);
});
test('recovery does not send another read after its deadline while sleeping',async()=>{
  let expired=false;
  const initial={status:202,data:{state:'PREPARING'}};
  const result=await recoverSubmission(initial,{
    expired:()=>expired,pause:async()=>{expired=true;},
    read:async()=>assert.fail('late read'),replay:async()=>assert.fail('late replay'),
  });
  assert.equal(result,initial);
});
