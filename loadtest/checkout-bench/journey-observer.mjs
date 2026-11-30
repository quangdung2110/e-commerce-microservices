import fs from 'node:fs';
import path from 'node:path';
import {dir,sql} from './prepare.mjs';
const name=process.argv[2];if(!/^[A-Za-z0-9_.-]+$/.test(name??''))throw Error('run name required');
const out=path.join(dir,'results',name),observed=new Map(),history=[];
const sleep=ms=>new Promise(r=>setTimeout(r,ms));
const query=(db,q)=>JSON.parse(sql(db,`SELECT coalesce(json_agg(s),'[]'::json)::text FROM (${q})s;`));
while(!fs.existsSync(path.join(out,'observation-stop'))){
  let rows=[];
  try{
    if(fs.existsSync(path.join(out,'sessions.jsonl')))rows=fs.readFileSync(path.join(out,'sessions.jsonl'),'utf8').trim().split('\n').filter(Boolean).map(JSON.parse);
    const pending=rows.filter(r=>r.paidAt&&!observed.has(r.actor));
    for(let i=0;i<pending.length;i+=200){
      const batch=pending.slice(i,i+200);if(batch.some(r=>!/^\d+$/.test(r.orderId)))throw Error('invalid order id');
      const ids=batch.map(r=>r.orderId).join(','),strings=batch.map(r=>`'${r.orderId}'`).join(',');
      const orders=new Map(query('order_service',`SELECT id::text,status,payment_status FROM orders WHERE id IN (${ids})`).map(r=>[r.id,r]));
      const stock=new Map(query('inventory_service',`SELECT order_id,state FROM order_reservation WHERE order_id IN (${strings})`).map(r=>[r.order_id,r.state]));
      const wallets=new Set(query('promotion_service',`SELECT used_order_id::text FROM user_coupon_wallets WHERE used_order_id IN (${ids}) AND status='USED'`).map(r=>r.used_order_id));
      for(const r of batch)if(orders.get(r.orderId)?.status==='PROCESSING'&&orders.get(r.orderId)?.payment_status==='PAID'&&stock.get(r.orderId)==='COMMITTED'&&(!r.hasVoucher||wallets.has(r.orderId))){
        observed.set(r.actor,{actor:r.actor,orderId:r.orderId,paidAt:r.paidAt,convergedAt:Date.now(),method:'owner-state observation upper bound; 2s polling plus query time'});
      }
    }
    const sample={at:Date.now(),completedClientSessions:rows.length,paid:rows.filter(r=>r.paidAt).length,pendingPaidConvergence:rows.filter(r=>r.paidAt&&!observed.has(r.actor)).length};
    history.push(sample);fs.appendFileSync(path.join(out,'convergence-timeline.jsonl'),JSON.stringify(sample)+'\n');
    fs.writeFileSync(path.join(out,'convergence.json'),JSON.stringify([...observed.values()]));
    const finishedPath=path.join(out,'generator-finished.json');
    if(fs.existsSync(finishedPath)){
      const finish=JSON.parse(fs.readFileSync(finishedPath));
      if((rows.length===finish.sessions&&sample.pendingPaidConvergence===0)||Date.now()>finish.injectionEnd+300000)break;
    }
  }catch(e){fs.appendFileSync(path.join(out,'convergence-errors.jsonl'),JSON.stringify({at:Date.now(),error:String(e.message).slice(0,250)})+'\n');}
  await sleep(2000);
}
fs.writeFileSync(path.join(out,'observer-finished.json'),JSON.stringify({at:Date.now(),observed:observed.size,samples:history.length}));
