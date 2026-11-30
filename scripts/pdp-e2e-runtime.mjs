import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import {execFileSync} from 'node:child_process';
import {randomUUID,createHash,createHmac} from 'node:crypto';

const evidence=path.resolve('docs/frontend/e2e-pdp-evidence-2026-10-15');
fs.mkdirSync(evidence,{recursive:true});
const privateDir=path.join(os.tmpdir(),'pdp-e2e-20261015');
fs.mkdirSync(privateDir,{recursive:true});
const statePath=path.join(privateDir,'state.json');
export let state=fs.existsSync(statePath)?JSON.parse(fs.readFileSync(statePath)):{};
export const sql=(db,q)=>execFileSync('docker',['exec','postgres','psql','-U','postgres','-d',db,'-At','-c',q],{encoding:'utf8'}).trim();
const clean=x=>JSON.parse(JSON.stringify(x,(k,v)=>/token|password|secret|authorization/i.test(k)?'[REDACTED]':typeof v==='string'?v.replace(/(https?:[^\s"]+)\?X-Amz-[^\s"]+/gi,'$1?[SIGNED-QUERY-REDACTED]'):v));
export function record(label,data){let safe=clean({at:new Date().toISOString(),label,...data});fs.appendFileSync(path.join(evidence,'runtime.jsonl'),JSON.stringify(safe)+'\n');console.log(JSON.stringify({label,status:safe.status,ms:safe.ms,code:safe.body?.code,...(!('body' in safe)?safe:{})}));}
export async function api(method,route,body,{admin=false,buyer=false,etag,key,origin='http://localhost:8088'}={}) {
 const headers={'Content-Type':'application/json','X-Request-Id':'pdp-qa-'+randomUUID(),'X-Correlation-ID':'pdp-qa-'+randomUUID(),'X-Causation-ID':'pdp-qa-'+randomUUID()};
 if(admin)headers.Authorization='Bearer '+state.adminToken;
 if(buyer)headers.Authorization='Bearer '+state.buyerToken;
 if(etag)headers['If-Match']=etag;if(key)headers['Idempotency-Key']=key;
 const started=Date.now();let r=await fetch(origin+route,{method,headers,body:body===undefined?undefined:JSON.stringify(body),signal:AbortSignal.timeout(20000)});let raw=await r.text();let data;try{data=JSON.parse(raw)}catch{data=raw.slice(0,1000)}
 return {status:r.status,ms:Date.now()-started,request_id:r.headers.get('x-request-id'),etag:r.headers.get('etag'),cache_control:r.headers.get('cache-control'),body:data};
}
export const save=()=>fs.writeFileSync(statePath,JSON.stringify(state));
export async function storagePut(bucket,key,bytes,contentType){
 const env=Object.fromEntries(JSON.parse(execFileSync('docker',['inspect','minio','--format','{{json .Config.Env}}'],{encoding:'utf8'})).map(x=>[x.slice(0,x.indexOf('=')),x.slice(x.indexOf('=')+1)]));
 const sha=x=>createHash('sha256').update(x).digest('hex'),hmac=(k,s)=>createHmac('sha256',k).update(s).digest();
 const uri='/'+bucket+'/'+key,stamp=new Date().toISOString().replace(/[:-]|\.\d{3}/g,''),day=stamp.slice(0,8),scope=day+'/us-east-1/s3/aws4_request',hash=sha(bytes);
 const canon=`PUT\n${uri}\n\nhost:localhost:9000\nx-amz-content-sha256:${hash}\nx-amz-date:${stamp}\n\nhost;x-amz-content-sha256;x-amz-date\n${hash}`;
 const signkey=hmac(hmac(hmac(hmac('AWS4'+env.MINIO_ROOT_PASSWORD,day),'us-east-1'),'s3'),'aws4_request');
 const sig=createHmac('sha256',signkey).update(`AWS4-HMAC-SHA256\n${stamp}\n${scope}\n${sha(canon)}`).digest('hex');
 const r=await fetch('http://localhost:9000'+uri,{method:'PUT',headers:{'x-amz-content-sha256':hash,'x-amz-date':stamp,Authorization:`AWS4-HMAC-SHA256 Credential=${env.MINIO_ROOT_USER}/${scope}, SignedHeaders=host;x-amz-content-sha256;x-amz-date, Signature=${sig}`,'Content-Type':contentType},body:bytes});if(!r.ok)throw Error('Storage '+r.status);return r.status;
}
const [cmd,arg]=process.argv.slice(2);
if(cmd==='init'){
 const source=fs.readFileSync('.tools/frontend-live/read.mjs','utf8');
 const password=source.match(/password:'([^']+)'/)[1];
 for(const [field,email] of [['adminToken','admin@technova.test'],['buyerToken','qa-cart-20261013@technova.test']]){
  const r=await api('POST','/api/v1/auth/sessions',{email,password});if(r.status!==200)throw Error('Login '+r.status);state[field]=r.body.access_token;
  save(); record('qa-login',{email,status:r.status});
 }
 const check=await api('GET','/api/v1/products?limit=2',undefined,{admin:true}); record('admin-session-check',check);
 save();
}else if(cmd==='probe'){
 for(let i=0;i<5;i++)record('baseline-pdp-'+i,await api('GET','/api/v1/storefront/products/dien-thoai-terra-x1'));
}else if(cmd==='catalog'){
 record('categories',await api('GET','/api/v1/categories',undefined,{admin:true}));
 record('attributes',await api('GET','/api/v1/attributes',undefined,{admin:true}));
 record('terra-admin',await api('GET','/api/v1/products/01a0eb4f-6b95-74ba-9280-1e4bdb2648f2',undefined,{admin:true}));
}else if(cmd==='get'){
 record('read-'+arg,await api('GET',arg,undefined,{admin:!arg.includes('storefront')&&!arg.includes('/reviews/products/')}));
}else if(cmd==='prepare'){
 const prefix='QA-PDP6-20261015';
 const media=(scope,n)=>Array.from({length:n},(_,i)=>({media_type:i===0?'VIDEO':'IMAGE',storage_key:`qa-pdp6/${scope}-${i}.${i===0?'mp4':'png'}`,sort_order:n-i,alt_text:`QA ${scope} ${i}`}));
 const input={category_id:'01a0eb4f-696d-779a-8131-d0070ecf00bb',name:'QA PDP 6 Gallery',slug:'qa-pdp6-20261015',description:'Dữ liệu QA riêng cho PDP01–PDP10.',attributes:{'thuong-hieu':'QA PDP'},media:media('product',21),skus:[
  {sku_code:prefix+'-A',base_price_vnd:100001,status:'ACTIVE',variant_attributes:{'cau-hinh':'128GB','mau-sac':'Xanh'},media:media('sku',11)},
  {sku_code:prefix+'-B',base_price_vnd:200003,status:'ACTIVE',variant_attributes:{'cau-hinh':'128GB','mau-sac':'Đen'}},
  {sku_code:prefix+'-C',base_price_vnd:300007,status:'ACTIVE',variant_attributes:{'cau-hinh':'256GB','mau-sac':'Bạc'},media:[{media_type:'VIDEO',storage_key:'qa-pdp6/video-only.mp4',sort_order:0,alt_text:'QA video only'}]},
  {sku_code:prefix+'-INACTIVE',base_price_vnd:900009,status:'INACTIVE',variant_attributes:{'cau-hinh':'512GB','mau-sac':'Đỏ'}}]};
 const r=await api('POST','/api/v1/products',input,{admin:true});record('prepare-product',r);if(r.status!==201)throw Error('Product create '+r.status);
 state.product=r.body;save();
 const a=await api('PATCH',`/api/v1/products/${r.body.product_id}/status`,{status:'ACTIVE'},{admin:true,etag:r.etag});record('activate-qa-product',a);save();
}else if(cmd==='pdp'){
 record('pdp-'+(arg??'qa'),await api('GET','/api/v1/storefront/products/'+(arg??state.product.slug)));
}else if(cmd==='media-upload'){
 const env=Object.fromEntries(JSON.parse(execFileSync('docker',['inspect','minio','--format','{{json .Config.Env}}'],{encoding:'utf8'})).map(x=>[x.slice(0,x.indexOf('=')),x.slice(x.indexOf('=')+1)]));
 const sha=x=>createHash('sha256').update(x).digest('hex');const hmac=(k,s)=>createHmac('sha256',k).update(s).digest();
 const all=[...state.product.media,...state.product.skus.flatMap(s=>s.media)];
 for(const m of all){
  if(m.storage_key.endsWith('sku-9.png'))continue; // Deliberate missing-object fixture.
  const file=m.media_type==='VIDEO'?'qa.mp4':'qa.png';const bytes=fs.readFileSync('docs/frontend/e2e-reviews-evidence-2026-10-13/media/'+file);
  const uri='/product-media/'+m.storage_key,stamp=new Date().toISOString().replace(/[:-]|\.\d{3}/g,''),day=stamp.slice(0,8),scope=day+'/us-east-1/s3/aws4_request',hash=sha(bytes);
  const canon=`PUT\n${uri}\n\nhost:localhost:9000\nx-amz-content-sha256:${hash}\nx-amz-date:${stamp}\n\nhost;x-amz-content-sha256;x-amz-date\n${hash}`;
  const signkey=hmac(hmac(hmac(hmac('AWS4'+env.MINIO_ROOT_PASSWORD,day),'us-east-1'),'s3'),'aws4_request');
  const sig=createHmac('sha256',signkey).update(`AWS4-HMAC-SHA256\n${stamp}\n${scope}\n${sha(canon)}`).digest('hex');
  const r=await fetch('http://localhost:9000'+uri,{method:'PUT',headers:{'x-amz-content-sha256':hash,'x-amz-date':stamp,Authorization:`AWS4-HMAC-SHA256 Credential=${env.MINIO_ROOT_USER}/${scope}, SignedHeaders=host;x-amz-content-sha256;x-amz-date, Signature=${sig}`,'Content-Type':m.media_type==='VIDEO'?'video/mp4':'image/png'},body:bytes});
  record('upload-qa-product-media',{key:m.storage_key,status:r.status,bytes:bytes.length});if(!r.ok)throw Error(await r.text());
 }
}else if(cmd==='stock'){
 for(const sku of state.product.skus.slice(0,2))record('stock-receipt',await api('POST','/api/v1/admin/inventory/stock-receipts',{warehouse_id:'01a10849-2835-73a2-b703-61e20ce30c08',sku_id:sku.sku_id,quantity:5,receipt_id:'PDP6-20261015',receipt_line_id:sku.sku_code,reason:'SUPPLIER_RECEIPT',goods_receipt_reference:'PDP6-20261015',evidence_reference:'E2E-PDP04'}, {admin:true,key:randomUUID()}));
}else if(cmd==='adjust-out'){
 record('stock-adjust-out',await api('POST','/api/v1/admin/inventory/stock-adjustments',{warehouse_id:'01a10849-2835-73a2-b703-61e20ce30c08',sku_id:state.product.skus[1].sku_id,direction:'DECREASE',quantity:5,adjustment_case_id:'PDP6-OUT-20261015',adjustment_line_id:'1',reason:'COUNT_LOSS',evidence_reference:'E2E-PDP04'}, {admin:true,key:randomUUID()}));
}else if(cmd==='prepare-status'){
 state.statusProducts={};
 for(const kind of ['draft','hidden','deleted','no-active']){
  const r=await api('POST','/api/v1/products',{category_id:state.product.category_id,name:'QA PDP6 '+kind,slug:'qa-pdp6-'+kind+'-20261015',attributes:{},skus:[{sku_code:'QA-PDP6-'+kind+'-20261015',base_price_vnd:12345,status:'ACTIVE',variant_attributes:{'cau-hinh':'QA','mau-sac':'QA'}}]},{admin:true});record('prepare-'+kind,r);if(r.status!==201)throw Error('Create '+kind);state.statusProducts[kind]=r.body;save();let etag=r.etag;
  if(kind!=='draft'){const a=await api('PATCH',`/api/v1/products/${r.body.product_id}/status`,{status:'ACTIVE'},{admin:true,etag});record('activate-'+kind,a);etag=a.etag;}
  if(kind==='hidden')record('hide-qa',await api('PATCH',`/api/v1/products/${r.body.product_id}/status`,{status:'HIDDEN'},{admin:true,etag}));
  if(kind==='deleted')record('delete-qa',await api('DELETE',`/api/v1/products/${r.body.product_id}`,undefined,{admin:true,etag}));
  if(kind==='no-active'){const sku=r.body.skus[0];record('deactivate-last-sku',await api('PUT',`/api/v1/products/${r.body.product_id}/skus/${sku.sku_id}`,{sku_code:sku.sku_code,base_price_vnd:sku.base_price_vnd,status:'INACTIVE',variant_attributes:sku.variant_attributes},{admin:true,etag}));}
 }
}else if(cmd==='prepare-reviews'){
 const owner=JSON.parse(Buffer.from(state.buyerToken.split('.')[1],'base64url')).sub;
 state.qaReviews??=[];save();
 for(let i=state.qaReviews.length+1;i<=25;i++){
  const sku=state.product.skus[(i-1)%3];let eligibility=sql('review_service',`select id from review.review_eligibilities where order_id='QA-PDP6-SEED-${i}' and product_id='${state.product.product_id}'`);
  if(!eligibility){eligibility=randomUUID();sql('review_service',`insert into review.review_eligibilities(id,order_id,product_id,sku_id,variant_name_snapshot,owner_user_id,status,completed_at,expires_at,product_name_snapshot) values('${eligibility}','QA-PDP6-SEED-${i}','${state.product.product_id}','${sku.sku_id}','PDP6 Variant ${(i-1)%3+1}','${owner}','PENDING',now(),now()+interval '30 days','QA PDP 6 Gallery')`);}
  const assets=[];
  if(i===23){for(const [file,type,ctype] of [['qa.png','IMAGE','image/png'],['qa.mp4','VIDEO','video/mp4']]){
   const bytes=fs.readFileSync('docs/frontend/e2e-reviews-evidence-2026-10-13/media/'+file);
   const up=await api('POST','/api/v1/reviews/media/upload-urls',{media_type:type,content_type:ctype,byte_size:bytes.length},{buyer:true});record('review-media-issue',up);if(up.status!==201)throw Error('Media issue');
   const instruction=up.body;fs.writeFileSync(path.join(privateDir,'last-upload.json'),JSON.stringify(instruction));
   const put=await fetch(instruction.upload.url,{method:instruction.upload.method,headers:instruction.upload.headers,body:bytes});record('review-media-put',{status:put.status});if(!put.ok)throw Error('Put '+put.status);assets.push(instruction.asset_id);
  }}
  const r=await api('POST','/api/v1/reviews',{eligibility_id:eligibility,rating:(i-1)%5+1,content:`QA-PDP6 review ${String(i).padStart(2,'0')}`,media_asset_ids:assets},{buyer:true});record('create-qa-review-'+i,r);if(r.status!==201)throw Error('Review create '+r.status);state.qaReviews.push(r.body);save();
 }
}else if(cmd==='review-visibility'){
 const hidden=state.qaReviews[23].review_id,removed=state.qaReviews[24].review_id;
 sql('review_service',`update review.reviews set status='HIDDEN_BY_REPORT',hidden_at=now(),active_report_count=3,first_reported_at=now() where id='${hidden}' and product_id='${state.product.product_id}';update review.reviews set status='REMOVED' where id='${removed}' and product_id='${state.product.product_id}';with c as(select product_id,count(*) filter(where rating=1) a,count(*) filter(where rating=2) b,count(*) filter(where rating=3) c,count(*) filter(where rating=4) d,count(*) filter(where rating=5) e,count(*) n,count(*) filter(where has_media) m,avg(rating)::numeric(3,2) av from review.reviews where product_id='${state.product.product_id}' and status='APPROVED' group by product_id) update review.product_rating_aggregates t set total_1_star=c.a,total_2_star=c.b,total_3_star=c.c,total_4_star=c.d,total_5_star=c.e,total_reviews=c.n,total_with_media=c.m,average_rating=c.av,review_revision=t.review_revision+1 from c where t.product_id=c.product_id`);
 record('read-fixture-visibility',{note:'SQL fixture for public read only; not evidence of moderation or completed-order workflow',hidden,removed});
 record('qa-official-reply',await api('PUT',`/api/v1/admin/reviews/${state.qaReviews[22].review_id}/reply`,{content:'QA-PDP6 official reply for media review 23'},{admin:true}));
 record('public-reviews-page1',await api('GET',`/api/v1/reviews/products/${state.product.product_id}?limit=20`));
 record('public-reviews-aggregate',await api('GET',`/api/v1/reviews/products/${state.product.product_id}/aggregate`));
}else if(cmd==='fault'){
 if(!['inventory-service','review-service','product-service'].includes(arg))throw Error('Unapproved fault target');
 try{execFileSync('docker',['pause',arg]);record('fault-start',{service:arg,automatic_restore_ms:35000});record('fault-pdp-'+arg,await api('GET','/api/v1/storefront/products/'+state.product.slug));await new Promise(r=>setTimeout(r,35000));}finally{execFileSync('docker',['unpause',arg]);record('fault-end',{service:arg});}
 record('after-fault-'+arg,await api('GET','/api/v1/storefront/products/'+state.product.slug));
}else if(cmd==='projection-fault'){
 const a=state.product.skus[0].sku_id,c=state.product.skus[2].sku_id;
 const backup=sql('inventory_service',`select row_to_json(s) from sku_availability_state s where sku_id='${c}'`);fs.writeFileSync(path.join(privateDir,'projection-backup.json'),backup);
 try{
  sql('inventory_service',`delete from sku_availability_state where sku_id='${c}';insert into sku_availability_dirty(sku_id,first_marked_at,mark_seq,claimed_seq,claimed_until,claim_started_at) values('${a}',now()-interval '40 seconds',1,1,now()+interval '5 minutes',now()) on conflict(sku_id) do update set first_marked_at=now()-interval '40 seconds',claimed_seq=sku_availability_dirty.mark_seq,claimed_until=now()+interval '5 minutes'`);
  record('projection-fault-start',{pending_sku:a,missing_sku:c});record('projection-fault-pdp',await api('GET','/api/v1/storefront/products/'+state.product.slug));await new Promise(r=>setTimeout(r,35000));
 }finally{
  sql('inventory_service',`delete from sku_availability_dirty where sku_id='${a}';insert into sku_availability_state select * from json_populate_record(null::sku_availability_state,'${backup}') on conflict(sku_id) do nothing`);record('projection-fault-restored',{sku_ids:[a,c]});
 }
}
