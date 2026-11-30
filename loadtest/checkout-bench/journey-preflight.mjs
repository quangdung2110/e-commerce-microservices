import fs from 'node:fs';
import path from 'node:path';
import {createHash} from 'node:crypto';
import {dir,repo,generated,sql,dc} from './prepare.mjs';
const hashes=JSON.parse(fs.readFileSync(path.join(generated,'source-hashes.json')));
const changed=Object.entries(hashes).filter(([p,h])=>!fs.existsSync(path.join(repo,p))||createHash('sha256').update(fs.readFileSync(path.join(repo,p))).digest('hex')!==h).map(([p])=>p);
if(changed.length)throw Error(`Backend source differs from build manifest: ${changed.join(', ')}`);
const jars=JSON.parse(fs.readFileSync(path.join(generated,'artifact-hashes.json')));
for(const [name,h] of Object.entries(jars))if(createHash('sha256').update(fs.readFileSync(path.join(generated,'jars',name))).digest('hex')!==h)throw Error(`Jar changed: ${name}`);
const cursor=JSON.parse(fs.readFileSync(path.join(generated,'cursor.json'))).next;
const fixtures=JSON.parse(fs.readFileSync(path.join(generated,'fixtures.json')));
const pending=sql('order_service',"SELECT count(*) FROM orders WHERE status NOT IN ('PROCESSING','CANCELLED')");
if(Number(pending))throw Error(`Pre-existing unresolved orders in isolated bench: ${pending}`);
const connectors=await(await fetch('http://127.0.0.1:38084/connectors?expand=status',{signal:AbortSignal.timeout(10000)})).json();
if(Object.keys(connectors).length!==2||Object.values(connectors).some(c=>c.status.connector.state!=='RUNNING'||!c.status.tasks.length||c.status.tasks.some(t=>t.state!=='RUNNING')))throw Error('CDC not ready');
const before=sql('promotion_service',"SELECT row_to_json(c)::text FROM (SELECT id,code,publication_status,start_time,end_time,revision FROM campaigns WHERE code='CHECKOUT-BENCH')c");
if(process.argv.includes('--renew-synthetic-campaign')){
  // Synthetic campaign only; do not mutate already reserved/used wallets or any existing orders.
  sql('promotion_service',"UPDATE campaigns SET end_time=now()+interval '7 days',revision=revision+1,updated_at=now() WHERE code='CHECKOUT-BENCH' AND publication_status='PUBLISHED'; UPDATE user_coupon_wallets w SET expired_at=now()+interval '7 days',updated_at=now() FROM promotions p WHERE w.promotion_id=p.id AND p.code='CHECKOUT-BENCH-VOUCHER' AND w.status='SAVED';");
}
const record={at:new Date().toISOString(),sourceFiles:Object.keys(hashes).length,jarsVerified:Object.keys(jars),cursor,remainingFreshFixtures:fixtures.length-cursor,cdc:connectors,campaignBefore:JSON.parse(before),campaignRenewed:process.argv.includes('--renew-synthetic-campaign'),services:dc(['ps','--format','json']).trim().split('\n').filter(Boolean).map(x=>{const r=JSON.parse(x);return {name:r.Name,state:r.State,health:r.Health};})};
fs.mkdirSync(path.join(dir,'results'),{recursive:true});
const file=path.join(dir,'results',`journey-preflight-${Date.now()}.json`);fs.writeFileSync(file,JSON.stringify(record,null,2));
console.log(JSON.stringify({file,sourceFiles:record.sourceFiles,cursor,remainingFreshFixtures:record.remainingFreshFixtures,campaignRenewed:record.campaignRenewed},null,2));
