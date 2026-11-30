import {api,state,record,save,sql} from './pdp-e2e-runtime.mjs';
import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {randomUUID} from 'node:crypto';
const [cmd]=process.argv.slice(2);
const checked=async(label,promise,status)=>{const r=await promise;record(label,r);if(r.status!==status)throw Error(label+' '+r.status);return r;};
if(cmd==='prepare-price'){
 const attr=state.priceAttribute?{body:state.priceAttribute}:await checked('price-create-attribute',api('POST','/api/v1/attributes',{code:'qa-pdp6-axis',name:'QA Label trước',value_type:'TEXT'},{admin:true}),201);state.priceAttribute=attr.body;save();
 const cat=await checked('price-create-category',api('POST','/api/v1/categories',{name:'QA PDP6 Price',slug:'qa-pdp6-price-20261015'},{admin:true}),201);state.priceCategory=cat.body;save();
 await checked('price-map-attribute',api('PUT',`/api/v1/categories/${cat.body.category_id}/attributes/${attr.body.attribute_id}`,{is_required:true,is_variant:true},{admin:true}),201);
 const p=await checked('price-create-product',api('POST','/api/v1/products',{category_id:cat.body.category_id,name:'QA PDP6 Price',slug:'qa-pdp6-price-20261015',attributes:{},skus:[{sku_code:'QA-PDP6-PRICE-20261015',base_price_vnd:111111,status:'ACTIVE',variant_attributes:{'qa-pdp6-axis':'Một'}}]},{admin:true}),201);state.priceProduct=p.body;save();
 await checked('price-activate',api('PATCH',`/api/v1/products/${p.body.product_id}/status`,{status:'ACTIVE'},{admin:true,etag:p.etag}),200);
 await checked('price-stock',api('POST','/api/v1/admin/inventory/stock-receipts',{warehouse_id:'01a10849-2835-73a2-b703-61e20ce30c08',sku_id:p.body.skus[0].sku_id,quantity:5,receipt_id:'PDP6-PRICE-20261015',receipt_line_id:'1',reason:'SUPPLIER_RECEIPT',goods_receipt_reference:'PDP6-PRICE',evidence_reference:'E2E-PDP10'},{admin:true,key:randomUUID()}),200);
}else if(cmd==='change-base-label'){
 await checked('price-change-label',api('PUT',`/api/v1/attributes/${state.priceAttribute.attribute_id}`,{code:'qa-pdp6-axis',name:'QA Label sau',value_type:'TEXT'},{admin:true}),200);
 const p=await checked('price-before-edit',api('GET',`/api/v1/products/${state.priceProduct.product_id}`,undefined,{admin:true}),200);const sku=state.priceProduct.skus[0];
 await checked('price-change-base',api('PUT',`/api/v1/products/${state.priceProduct.product_id}/skus/${sku.sku_id}`,{sku_code:sku.sku_code,base_price_vnd:222223,status:'ACTIVE',variant_attributes:sku.variant_attributes},{admin:true,etag:p.etag}),200);
 record('price-pdp-after-base',await api('GET','/api/v1/storefront/products/'+state.priceProduct.slug));
}else if(cmd==='markdown'){
 const c=await checked('price-create-campaign',api('POST','/api/v1/admin/promotion-campaigns',{code:'QA_PDP6_20261015',name:'QA PDP6 price only',start_time:new Date(Date.now()-60000).toISOString(),end_time:new Date(Date.now()+1800000).toISOString()},{admin:true,key:randomUUID()}),201);state.priceCampaign=c.body;save();
 const m=await checked('price-create-markdown',api('POST',`/api/v1/admin/promotion-campaigns/${c.body.id}/markdown-rules`,{product_id:state.priceProduct.product_id,discount:{type:'FIXED_VND',value:{amount_minor:10001,currency:'VND'}},priority:777,is_enabled:true},{admin:true,etag:c.etag,key:randomUUID()}),201);
 const g=await checked('price-campaign-read',api('GET',`/api/v1/admin/promotion-campaigns/${c.body.id}`,undefined,{admin:true}),200);
 await checked('price-publish-campaign',api('POST',`/api/v1/admin/promotion-campaigns/${c.body.id}/transitions`,{target_status:'PUBLISHED',reason:'PDP10 QA isolated product'},{admin:true,etag:g.etag,key:randomUUID()}),200);
}else if(cmd==='cart'){
 record('buyer-cart-'+Date.now(),await api('GET','/api/v1/carts/mine',undefined,{buyer:true}));
}else if(cmd==='verify-final'){
 const p=await checked('final-public-product',api('GET','/api/v1/storefront/products/'+state.product.slug),200);
 const grouped=id=>p.body.media.filter(m=>m.sku_id===id);
 assert.equal(grouped(null).length,20); assert.equal(grouped(state.product.skus[0].sku_id).length,10);
 for(const id of [null,...p.body.skus.map(s=>s.sku_id)]) {const orders=grouped(id).map(m=>m.sort_order);assert.deepEqual(orders,[...orders].sort((a,b)=>a-b));}
 assert.equal(p.body.skus.length,3); assert.ok(!JSON.stringify(p.body).includes('storage_key'));
 assert.match(p.body.skus[0].thumbnail_url,/sku-10\.png$/);assert.match(p.body.skus[2].thumbnail_url,/product-20\.png$/);
 const page=await checked('final-public-review-page',api('GET',`/api/v1/reviews/products/${state.product.product_id}?limit=20`),200);
 const next=await checked('final-public-review-next',api('GET',`/api/v1/reviews/products/${state.product.product_id}?limit=20&cursor=${encodeURIComponent(page.body.next_cursor)}`),200);
 const reviews=[...page.body.items,...next.body.items];assert.equal(reviews.length,23);assert.equal(new Set(reviews.map(r=>r.review_id)).size,23);
 assert.ok(!reviews.some(r=>[state.qaReviews[23].review_id,state.qaReviews[24].review_id].includes(r.review_id)));
 const privateFields=Object.keys(reviews[0]).filter(k=>/eligibility|report_count|owner_user|legal_reason/.test(k));assert.deepEqual(privateFields,[]);
 const price=await checked('final-price-product',api('GET','/api/v1/storefront/products/'+state.priceProduct.slug),200);
 assert.equal(price.body.skus[0].base_price_vnd,222223);assert.equal(price.body.skus[0].selling_price_vnd,212222);assert.equal(price.body.variant_axes[0].name,'QA Label sau');
 const cart=await checked('final-price-cart',api('GET','/api/v1/carts/mine',undefined,{buyer:true}),200);
 const line=cart.body.items.find(x=>x.sku_id===state.priceProduct.skus[0].sku_id);assert.equal(line.current_price.amount_minor,212222);assert.equal(line.unit_price_at_add.amount_minor,111111);
 const admin=JSON.parse(Buffer.from(state.adminToken.split('.')[1],'base64url')).sub;
 const report=sql('review_service',`SELECT count(*) FROM review.review_reports WHERE detail='QA-PDP6 login report test 20261015' AND review_id='${state.qaReviews[22].review_id}' AND reporter_user_id='${admin}' AND status='PENDING'`);assert.equal(report,'1');
 record('final-assertions',{projection_caps:'20 product / 10 SKU',media_sorted:true,public_skus:3,unique_approved_reviews:23,private_review_fields:privateFields,storage_key_exposed:false,price:212222,base_price:222223,attribute_label:'QA Label sau',cart_price_at_add:111111,report_correct_owner_and_review:true});
}else if(cmd==='cleanup'){
 const before=await checked('cleanup-cart-before',api('GET','/api/v1/carts/mine',undefined,{buyer:true}),200);
 const own=[state.product.skus[2].sku_id,state.priceProduct.skus[0].sku_id];const keep=before.body.items.filter(x=>!own.includes(x.sku_id));
 await checked('cleanup-cart-remove-own-fixtures',api('DELETE','/api/v1/carts/mine/items',{sku_ids:own},{buyer:true,key:randomUUID()}),200);
 const after=await checked('cleanup-cart-after',api('GET','/api/v1/carts/mine',undefined,{buyer:true}),200);
 const stable=items=>items.map(({sku_id,quantity,unit_price_at_add,added_at,updated_at})=>({sku_id,quantity,unit_price_at_add,added_at,updated_at}));assert.deepEqual(stable(after.body.items),stable(keep));
 const campaign=await checked('cleanup-campaign-read',api('GET',`/api/v1/admin/promotion-campaigns/${state.priceCampaign.id}`,undefined,{admin:true}),200);
 await checked('cleanup-campaign-cancel',api('POST',`/api/v1/admin/promotion-campaigns/${state.priceCampaign.id}/transitions`,{target_status:'CANCELLED',reason:'PDP6 QA finished; isolated price fixture only'},{admin:true,etag:campaign.etag,key:randomUUID()}),200);
 const paused=execFileSync('docker',['ps','--filter','status=paused','--format','{{.Names}}'],{encoding:'utf8'}).trim();assert.equal(paused,'');
 record('cleanup-summary',{unrelated_cart_rows_unchanged:true,remaining_units:after.body.total_units,paused_containers:paused,qa_campaign:'CANCELLED',fixtures_kept_for_reproduction:true});
}else if(cmd==='assert-public'){
 const p=await checked('public-dto-check',api('GET','/api/v1/storefront/products/'+state.product.slug),200);
 const r=await checked('public-review-dto-check',api('GET',`/api/v1/reviews/products/${state.product.product_id}?limit=20`),200);
 const keys=x=>x&&typeof x==='object'?Object.entries(x).flatMap(([k,v])=>[k,...keys(v)]):[];
 const pk=keys(p.body),rk=keys(r.body);
 record('public-privacy-assertions',{pdp_storage_key:pk.includes('storage_key'),review_private_fields:rk.filter(k=>/eligibility|report_count|owner_user|legal_reason|hidden_at|removed_at/i.test(k)),media_count:p.body.media?.length,sku_media:p.body.skus?.map(s=>({sku_id:s.sku_id,thumbnail:s.thumbnail_url,media:s.media?.length}))});
 record('anonymous-add',await api('POST','/api/v1/carts/mine/items',{sku_id:state.product.skus[0].sku_id,delta:3},{key:randomUUID()}));
 record('anonymous-report',await api('POST',`/api/v1/reviews/${state.qaReviews[0].review_id}/reports`,{reason:'SPAM',detail:null},{key:randomUUID()}));
}
