import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { execFileSync } from 'node:child_process';
import { randomUUID, createHmac } from 'node:crypto';

const dir = path.join(os.tmpdir(), 'payment-e2e-20261014');
fs.mkdirSync(dir, { recursive: true });
const evidence = path.resolve(process.env.PAYMENT_QA_EVIDENCE_DIR ?? 'docs/frontend/e2e-payment-evidence-2026-10-14');
fs.mkdirSync(evidence, { recursive: true });
const statePath = path.join(dir, 'private-state.json');
let state = fs.existsSync(statePath) ? JSON.parse(fs.readFileSync(statePath)) : { orders: {} };
const clean = x => JSON.parse(JSON.stringify(x, (k,v) => /secret|token|password|publishable_key/i.test(k) ? '[REDACTED]' : v));
function record(label, x) { const safe = clean(x); fs.appendFileSync(path.join(evidence,'runtime.jsonl'),JSON.stringify({at:new Date().toISOString(),label,...safe})+'\n'); console.log(JSON.stringify({label,...safe})); }
function save() { fs.writeFileSync(statePath,JSON.stringify(state)); }
async function api(method, route, body, key, admin=false) {
  const headers = {'Content-Type':'application/json','X-Correlation-ID':'pay-e2e-'+randomUUID(),'X-Causation-ID':'pay-e2e-'+randomUUID()};
  if (state[admin?'adminToken':'token']) headers.Authorization = `Bearer ${state[admin?'adminToken':'token']}`;
  if (key) headers['Idempotency-Key'] = key;
  const r = await fetch('http://localhost:8088'+route,{method,headers,body:body?JSON.stringify(body):undefined});
  return {status:r.status,body:await r.json().catch(()=>null),request_id:r.headers.get('x-request-id')};
}
const sql = (db,q) => execFileSync('docker',['exec','postgres','psql','-U','postgres','-d',db,'-At','-c',q],{encoding:'utf8'}).trim();
const pause = ms => new Promise(r=>setTimeout(r,ms));
async function read(id) { return api('GET',`/api/v1/orders/${id}`); }
async function poll(id, predicate, seconds=40) { let r; const end=Date.now()+seconds*1000; do { r=await read(id); if(predicate(r.body)) return r; await pause(1000); } while(Date.now()<end); return r; }
function stripe(args) { let out; try { out=execFileSync('docker',['exec','stripe-listener','stripe',...args],{encoding:'utf8',stdio:['ignore','pipe','pipe']}); } catch(e) { out=(e.stdout||'')+(e.stderr||''); } try{return JSON.parse(out);}catch{return {error:String(out).replace(/(?:sk|rk)_test_\S+/g,'[REDACTED]')}} }
function stripeSummary(r) { const pi=r.error?.payment_intent??r;return {id:pi.id,status:pi.status,livemode:pi.livemode,amount:pi.amount,amount_received:pi.amount_received,currency:pi.currency,error_code:r.error?.code,decline_code:r.error?.decline_code,message:r.error?.message,latest_charge:pi.latest_charge,metadata:pi.metadata}; }
let providerEnv;
function providerConfig(){ if(!providerEnv){providerEnv=Object.fromEntries(JSON.parse(execFileSync('docker',['inspect','payment-service','--format','{{json .Config.Env}}'],{encoding:'utf8'})).map(s=>{const i=s.indexOf('=');return [s.slice(0,i),s.slice(i+1)];}));}return providerEnv; }
async function provider(method,route,body){const key=providerConfig().PAYMENT_STRIPE_SECRET_KEY;if(!key.startsWith('sk_test_'))throw Error('Sandbox key required');const r=await fetch('https://api.stripe.com/v1/'+route,{method,headers:{Authorization:`Bearer ${key}`,'Content-Type':'application/x-www-form-urlencoded'},body:body?new URLSearchParams(body):undefined});return {status:r.status,body:await r.json()};}
async function replayEvent(event){if(event.livemode!==false)throw Error('Test event required');const payload=JSON.stringify(event);const t=Math.floor(Date.now()/1000);const secret=providerConfig().PAYMENT_STRIPE_WEBHOOK_SECRETS.split(',')[0];const sig=createHmac('sha256',secret).update(`${t}.${payload}`).digest('hex');const r=await fetch('http://localhost:8088/v1/payments/webhook/stripe',{method:'POST',headers:{'Content-Type':'application/json','Stripe-Signature':`t=${t},v1=${sig}`},body:payload});return {event_id:event.id,event_type:event.type,status:r.status,body:await r.text()};}
const [cmd, name, arg] = process.argv.slice(2);
if(cmd==='init'||cmd==='refresh') {
  const source = fs.readFileSync(process.env.PAYMENT_QA_CREDENTIAL_SOURCE,'utf8');
  const pw = source.match(/\$PW\s*=\s*'([^']+)'/)[1];
  for(const [field,email] of [['token','qa-cart-20261013@technova.test'],['adminToken','admin@technova.test']]) {
    const r=await api('POST','/api/v1/auth/sessions',{email,password:pw}); if(r.status!==200)throw Error(`Login ${r.status}`);state[field]=r.body.access_token;
  }
  if(cmd==='refresh'){save();} else {
  const addresses=await api('GET','/api/v1/users/me/addresses'); record('addresses',addresses);
  state.address=addresses.body.items?.[0]?.id ?? addresses.body[0]?.id ?? addresses.body.addresses?.[0]?.id;
  state.originalCart=(await api('GET','/api/v1/carts/mine')).body; record('original-cart',{body:state.originalCart});save();
  }
} else if(cmd==='options') {
  const p=await api('POST','/api/v1/checkout/preview',{delivery_address_id:state.address},randomUUID());if(p.status!==200)throw Error(JSON.stringify(clean(p)));
  const r=await api('GET',`/api/v1/checkout/previews/${p.body.checkout_token}/voucher-options`);record('payment-voucher-options',r);
} else if(cmd==='save-voucher') {
  record('payment-save-voucher',await api('PUT',`/api/v1/me/promotion-vouchers/${name}`,{}));
} else if(cmd==='stock') {
  record('qa-stock-receipt',await api('POST','/api/v1/admin/inventory/stock-receipts',{warehouse_id:'01a10849-2835-73a2-b703-61e20ce30c08',sku_id:'01a0f1ee-dea4-7e56-b902-fcf25529178b',quantity:20,receipt_id:'PAY-QA-20261014',receipt_line_id:'1',reason:'SUPPLIER_RECEIPT',goods_receipt_reference:'PAY-QA-20261014',evidence_reference:'E2E-PAY01-13-LOCAL-SANDBOX'},randomUUID(),true));
} else if(cmd==='create') {
  if(!state.address)throw Error('Missing address');
  const cart=(await api('GET','/api/v1/carts/mine')).body;
  if(cart.items?.length)await api('DELETE','/api/v1/carts/mine/items',{sku_ids:cart.items.map(i=>i.sku_id)},randomUUID());
  const addKey=randomUUID();let add;
  for(let retry=0;retry<7;retry++){
    add=await api('POST','/api/v1/carts/mine/items',{sku_id:'01a0f1ee-dea4-7e56-b902-fcf25529178b',delta:1},addKey);record(name+'-cart',add);
    if(add.status!==503)break;
    if(retry<6)await pause(5000);
  }
  if(![200,201].includes(add.status))throw Error('QA cart add failed: '+add.status);
  const key=randomUUID();let preview;for(let i=0;i<4;i++){preview=await api('POST','/api/v1/checkout/preview',{delivery_address_id:state.address,...(arg?{promotion_id:arg}:{})},key);if(preview.status!==503)break;record(name+'-preview-transient',preview);await pause(2000);}
  if(preview.status!==200)throw Error(JSON.stringify(clean(preview)));
  let s=await api('POST','/api/v1/checkout/submit',{checkout_token:preview.body.checkout_token});
  const end=Date.now()+45000;while(!s.body?.order_id&&Date.now()<end){await pause(1500);s=await api('GET',`/api/v1/checkout/submissions/${preview.body.checkout_token}`);}
  record(name+'-submit',s);if(!s.body?.order_id)throw Error('No order');
  state.orders[name]={id:String(s.body.order_id),pi:s.body.payment?.client_secret?.split('_secret_')[0],created:new Date().toISOString()};save();record(name+'-detail',await read(state.orders[name].id));
} else if(cmd==='read') {
  const id=state.orders[name]?.id??name;record(name+'-detail',await read(id));record(name+'-attempt',await api('GET',`/api/v1/orders/${id}/payment-attempts/${arg??1}`));
  record(name+'-payment-db',{rows:sql('payment_service',`select order_id,payment_attempt_number,status,decline_count,provider_transaction_id,expires_at,requires_manual_review from payment_transactions where order_id=${id} order by payment_attempt_number`)});
} else if(cmd==='retry-loss') {
  const o=state.orders[name];const key=randomUUID();const body={return_url:`http://localhost:3000/orders/${o.id}/payment/complete`};
  const route=`/api/v1/orders/${o.id}/payment-attempts`;
  const response=await fetch('http://localhost:8088'+route,{method:'POST',headers:{Authorization:`Bearer ${state.token}`,'Content-Type':'application/json','Idempotency-Key':key},body:JSON.stringify(body)});
  await response.body?.cancel();record(name+'-lost-response',{key,discarded_response_body:true});
  const replay=await api('POST',route,body,key);record(name+'-lost-response-replay',replay);
  await pause(2000);record(name+'-lost-response-final',await read(o.id));
  if(replay.body?.operation_id)record(name+'-lost-response-operation',await api('GET',`/api/v1/order-operations/${replay.body.operation_id}`));
} else if(cmd==='near-deadline') {
  const o=state.orders[name];const d=(await read(o.id)).body;const active=d.payment.active_attempt_number;const pi=sql('payment_service',`select provider_transaction_id from payment_transactions where order_id=${o.id} and payment_attempt_number=${active}`);
  record(name+'-near-deadline-failure',{body:stripeSummary((await provider('POST',`payment_intents/${pi}/confirm`,{payment_method:'pm_card_chargeDeclinedLostCard'})).body)});
  await poll(o.id,d=>d.payment_status==='FAILED',20);
  const deadline=Date.parse(d.payment.payment_deadline_at);while(Date.now()<deadline-10000)await pause(1000);
  let accepted;try{execFileSync('docker',['pause','payment-service']);record(name+'-payment-paused',{at:new Date().toISOString(),deadline:d.payment.payment_deadline_at});accepted=await api('POST',`/api/v1/orders/${o.id}/payment-attempts`,{return_url:`http://localhost:3000/orders/${o.id}/payment/complete`},randomUUID());record(name+'-near-deadline-retry',accepted);while(Date.now()<deadline+5000)await pause(1000);}finally{execFileSync('docker',['unpause','payment-service']);record(name+'-payment-resumed',{at:new Date().toISOString()});}
  record(name+'-near-deadline-final',await poll(o.id,d=>d.order_status==='CANCELLED',40));if(accepted?.body.operation_id)record(name+'-near-deadline-operation',await api('GET',`/api/v1/order-operations/${accepted.body.operation_id}`));
} else if(cmd==='race') {
  const o=state.orders[name];const admin=arg==='admin';const [capture,cancel]=await Promise.all([provider('POST',`payment_intents/${o.pi}/confirm`,{payment_method:'pm_card_visa'}),api('POST',`/api/v1/${admin?'admin/':''}orders/${o.id}/cancellation-requests`,{reason_code:admin?'ADMIN_FORCE_CANCEL':'USER_CANCEL'},randomUUID(),admin)]);
  record(name+'-race',{capture:{status:capture.status,body:stripeSummary(capture.body)},cancel});record(name+'-race-final',await poll(o.id,d=>['PROCESSING','CANCELLED'].includes(d.order_status),40));
  record(name+'-inventory',{rows:sql('inventory_service',`select order_id,state,payment_reference,release_reason,revision from order_reservation where order_id='${o.id}'`)});
} else if(cmd==='replay') {
  const o=state.orders[name];const rows=sql('payment_service',`select stripe_event_id from webhook_logs where payment_transaction_id=(select id from payment_transactions where order_id=${o.id} and payment_attempt_number=1) order by id desc`).split('\n');
  for(const eid of rows){if(!eid)continue;const event=await provider('GET',`events/${eid}`);record(name+'-replay',{results:await Promise.all([replayEvent(event.body),replayEvent(event.body)])});}
  record(name+'-after-replay',await read(o.id));
} else if(cmd==='dispute') {
  const o=state.orders[name];const r=await provider('POST',`payment_intents/${o.pi}/confirm`,{payment_method:'pm_card_createDispute'});record(name+'-dispute-capture',{status:r.status,body:stripeSummary(r.body)});record(name+'-detail',await poll(o.id,d=>d.payment_status==='PAID',30));
  const events=await provider('GET','events?type=charge.dispute.created&limit=20');const e=events.body.data?.find(e=>e.data.object.payment_intent===o.pi);if(e){record(name+'-dispute-event',await replayEvent(e));}else record(name+'-dispute-event',{found:false});
} else if(cmd==='balance-audit') {
  const result=await provider('GET',`balance_transactions/${name}`);
  const b=result.body;record('balance-currency-audit',{status:result.status,body:{id:b.id,currency:b.currency,amount:b.amount,fee:b.fee,net:b.net,type:b.type,source:b.source}});
} else if(cmd==='reconciliation-audit') {
  const ids=[...new Set(['770041',...Object.values(state.orders).map(o=>o.id)])];
  if(ids.some(id=>!/^\d+$/.test(id)))throw Error('Invalid QA order id');
  record('reconciliation-payment-observations',{rows:sql('payment_service',`select order_id,payment_attempt_number,status,financial_state_version,provider_status_snapshot,provider_synced_at,requires_manual_review from payment_transactions where order_id in (${ids.join(',')}) order by order_id,payment_attempt_number`)});
  record('reconciliation-runs-final',{rows:sql('payment_service',`select id,lane,status,started_at,finished_at,scanned_count,drift_count,corrected_count,error_message from reconciliation_runs where started_at>'2026-10-14T15:25:00Z' order by id`)});
  record('reconciliation-review-cases',{rows:sql('payment_service',`select p.order_id,p.payment_attempt_number,c.id,c.reason_code,c.case_status from payment_review_cases c join payment_transactions p on p.id=c.payment_transaction_id where p.order_id in (${ids.join(',')}) order by p.order_id,p.payment_attempt_number`)});
} else if(cmd==='audit') {
  const rows=sql('payment_service',`select order_id,provider_transaction_id from payment_transactions where order_id in (${Object.values(state.orders).map(o=>o.id).join(',')}) order by order_id,payment_attempt_number`).split('\n');
  const providerRows=[];for(const line of rows){const [order_id,pi]=line.split('|');const r=await provider('GET',`payment_intents/${pi}`);providerRows.push({order_id,...stripeSummary(r.body)});}record('provider-audit',{rows:providerRows});
  record('voucher-repair-final',{rows:sql('promotion_service',`select promotion_id,status,used_order_id,discount_amount_vnd from user_coupon_wallets where user_id='a49178e9-9a60-4d38-b358-ffbd2b5dcb85' and promotion_id=10`)});
  record('operations-final',{rows:sql('order_service',`select order_id,operation_type,status,problem->>'code' from order_operations where order_id in (${Object.values(state.orders).map(o=>o.id).join(',')}) order by created_at`)});
  record('review-cases-final',{rows:sql('payment_service',`select p.order_id,p.payment_attempt_number,c.reason_code,c.case_status,c.opened_by,c.evidence from payment_review_cases c join payment_transactions p on p.id=c.payment_transaction_id where p.order_id in (${Object.values(state.orders).map(o=>o.id).join(',')}) order by p.order_id,p.payment_attempt_number`)});
} else if(cmd==='snapshot') {
  record('final-orders',{rows:sql('order_service',`select order_code,status,payment_status,payment_deadline_at,saga_phase from orders where id in (${Object.values(state.orders).map(o=>o.id).join(',')}) order by id`)});
  record('final-reservations',{rows:sql('inventory_service',`select order_id,state,payment_reference,release_reason,revision from order_reservation where order_id in (${Object.values(state.orders).map(o=>`'${o.id}'`).join(',')}) order by order_id`)});
  record('final-payments',{rows:sql('payment_service',`select order_id,payment_attempt_number,status,decline_count,amount_minor,expires_at,requires_manual_review from payment_transactions where order_id in (${Object.values(state.orders).map(o=>o.id).join(',')}) order by order_id,payment_attempt_number`)});
} else if(cmd==='decline-loop') {
  const o=state.orders[name];for(let i=0;i<Number(arg??5);i++){const r=stripe(['payment_intents','confirm',o.pi,'--payment-method','pm_card_chargeDeclined']);record(name+'-decline-'+(i+2),{provider:stripeSummary(r)});await pause(1800);record(name+'-decline-state-'+(i+2),{rows:sql('payment_service',`select status,decline_count from payment_transactions where order_id=${o.id}`)});}
  record(name+'-detail',await poll(o.id,d=>d.payment_status==='FAILED',20));
} else if(cmd==='confirm') {
  const o=state.orders[name];let pi=arg?.includes(':')?arg.split(':')[0]:o.pi;const pm=arg?.includes(':')?arg.split(':')[1]:(arg??'pm_card_visa');
  if(pi==='latest')pi=sql('payment_service',`select provider_transaction_id from payment_transactions where order_id=${o.id} order by payment_attempt_number desc limit 1`);
  const r=stripe(['payment_intents','confirm',pi,'--payment-method',pm,'--return-url',`http://localhost:3000/orders/${o.id}/payment/complete?attempt=1`]);record(name+'-stripe-confirm',{body:stripeSummary(r)});
  record(name+'-detail',await poll(o.id,d=>d.payment_status==='PAID'||d.payment_status==='FAILED',12));
} else if(cmd==='restore-cart') {
  const cart=(await api('GET','/api/v1/carts/mine')).body;if(cart.items?.length)await api('DELETE','/api/v1/carts/mine/items',{sku_ids:cart.items.map(i=>i.sku_id)},randomUUID());
  for(const i of state.originalCart.items??[]){
    const restoreKey=randomUUID();let restored;
    for(let retry=0;retry<7;retry++){
      restored=await api('POST','/api/v1/carts/mine/items',{sku_id:i.sku_id,delta:i.quantity},restoreKey);
      record('restore-cart-item',restored);
      if(restored.status!==503)break;
      if(retry<6)await pause(5000);
    }
    if(![200,201].includes(restored.status))throw Error('QA cart restoration failed: '+restored.status);
  }
  const restoredCart=await api('GET','/api/v1/carts/mine');record('restored-cart',restoredCart);
  const quantities=items=>JSON.stringify((items??[]).map(i=>[i.sku_id,i.quantity]).sort());
  if(restoredCart.status!==200||quantities(restoredCart.body.items)!==quantities(state.originalCart.items))throw Error('QA cart differs from original snapshot');
} else if(cmd==='retry'||cmd==='cancel') {
  const id=state.orders[name]?.id??name;
  const key=arg??randomUUID();const body=cmd==='retry'?{return_url:`http://localhost:3000/orders/${id}/payment/complete`}:{reason_code:'USER_CANCEL'};
  const route=`/api/v1/orders/${id}/${cmd==='retry'?'payment-attempts':'cancellation-requests'}`;
  const results=await Promise.all(Array.from({length:3},()=>api('POST',route,body,key)));
  record(name+'-'+cmd+'-concurrent',{key,results});
  const op=results.find(r=>r.body?.operation_id)?.body.operation_id;
  if(op){let r;for(let i=0;i<30;i++){r=await api('GET',`/api/v1/order-operations/${op}`);if(!['ACCEPTED','RUNNING'].includes(r.body?.status))break;await pause(1000);}record(name+'-'+cmd+'-operation',r);}
  record(name+'-detail',await read(id));
} else if(cmd==='stripe') { record(name+'-stripe',{body:stripe(JSON.parse(arg))}); }
else throw Error('Unknown command');
