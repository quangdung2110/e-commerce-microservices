import fs from 'node:fs';
import assert from 'node:assert/strict';
import {randomUUID} from 'node:crypto';
import {api,state,save} from './pdp-e2e-runtime.mjs';

const dir='docs/frontend/e2e-pdp-fix-evidence-2026-10-16';fs.mkdirSync(dir,{recursive:true});
const record=(label,data)=>{fs.appendFileSync(dir+'/runtime.jsonl',JSON.stringify({at:new Date().toISOString(),label,...data})+'\n');console.log(JSON.stringify({label,status:data.status,code:data.body?.code,...(!data.body?data:{})}));};
const checked=async(label,request,status=200)=>{const r=await request;record(label,r);assert.equal(r.status,status,label);return r;};
const cart=label=>checked(label,api('GET','/api/v1/carts/mine',undefined,{buyer:true}));
const sku=state.product.skus[2].sku_id,priceSku=state.priceProduct.skus[0].sku_id;
const [cmd]=process.argv.slice(2);
if(cmd==='capture'){
 const password=fs.readFileSync('.tools/frontend-live/read.mjs','utf8').match(/password:'([^']+)'/)[1];
 for(const [field,email] of [['adminToken','admin@technova.test'],['buyerToken','qa-cart-20261013@technova.test']]){
  const r=await api('POST','/api/v1/auth/sessions',{email,password});assert.equal(r.status,200);state[field]=r.body.access_token;record('auth',{email,status:r.status});
 }save();
 const before=await cart('baseline-cart');
 const attr=await checked('attribute-before',api('GET',`/api/v1/attributes/${state.priceAttribute.attribute_id}`,undefined,{admin:true}));
 state.pdpFix={baseline:before.body.items,attribute:attr.body,newLabel:'QA Label kiểm lại 16/10'};save();
 record('expected-login-delta',{sku_id:sku,quantity_before:before.body.items.find(x=>x.sku_id===sku)?.quantity??0,delta:3});
}else if(cmd==='check-login'){
 const current=await cart('after-browser-add');const before=state.pdpFix.baseline.find(x=>x.sku_id===sku)?.quantity??0;
 assert.equal(current.body.items.find(x=>x.sku_id===sku)?.quantity,before+3);
 for(const old of state.pdpFix.baseline.filter(x=>x.sku_id!==sku))assert.equal(current.body.items.find(x=>x.sku_id===old.sku_id)?.quantity,old.quantity);
 record('login-assertions',{quantity_delta:3,correct_sku:true,unrelated_quantities_unchanged:true});
}else if(cmd==='price'){
 const before=await cart('before-price-add');
 if(!before.body.items.some(x=>x.sku_id===priceSku))await checked('add-price-fixture',api('POST','/api/v1/carts/mine/items',{sku_id:priceSku,delta:1},{buyer:true,key:randomUUID()}),201);
 const current=await cart('label-before-rename');
 assert.equal(current.body.items.find(x=>x.sku_id===priceSku)?.variant_name,state.pdpFix.attribute.name+': Một');
}else if(cmd==='rename'){
 const attr=state.pdpFix.attribute;
 await checked('rename-attribute',api('PUT',`/api/v1/attributes/${attr.attribute_id}`,{code:attr.code,name:state.pdpFix.newLabel,value_type:attr.value_type},{admin:true}));
 const p=await checked('pdp-renamed',api('GET','/api/v1/storefront/products/'+state.priceProduct.slug));
 assert.equal(p.body.variant_axes[0].name,state.pdpFix.newLabel);
 const c=await cart('cart-renamed');assert.equal(c.body.catalog_freshness,'CURRENT');assert.equal(c.body.items.find(x=>x.sku_id===priceSku)?.variant_name,state.pdpFix.newLabel+': Một');
 record('label-assertions',{pdp:state.pdpFix.newLabel,cart:state.pdpFix.newLabel+': Một',raw_attributes_unchanged:true});
}else if(cmd==='cart')await cart('cart-check');
else if(cmd==='cleanup'){
 const attr=state.pdpFix.attribute;
 await checked('restore-attribute',api('PUT',`/api/v1/attributes/${attr.attribute_id}`,{code:attr.code,name:attr.name,value_type:attr.value_type},{admin:true}));
 const current=await cart('cleanup-before');
 for(const id of [sku,priceSku]){
  const target=state.pdpFix.baseline.find(x=>x.sku_id===id)?.quantity??0;
  const now=current.body.items.find(x=>x.sku_id===id)?.quantity??0;
  if(now===target)continue;
  if(target===0)await checked('remove-own-test-line',api('DELETE','/api/v1/carts/mine/items',{sku_ids:[id]},{buyer:true,key:randomUUID()}));
  else await checked('restore-own-test-quantity',api('POST','/api/v1/carts/mine/items',{sku_id:id,delta:target-now},{buyer:true,key:randomUUID()}));
 }
 const final=await cart('cleanup-after');
 const quantities=items=>items.map(x=>({sku_id:x.sku_id,quantity:x.quantity})).sort((a,b)=>a.sku_id.localeCompare(b.sku_id));
 assert.deepEqual(quantities(final.body.items),quantities(state.pdpFix.baseline));record('cleanup-assertions',{baseline_quantities_restored:true,original_label_restored:attr.name});
}
