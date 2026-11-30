import fs from 'node:fs';
import path from 'node:path';
import {dir,options,run,write} from './bench.mjs';
import {inventoryRun} from './inventory.mjs';

const opt=options(process.argv.slice(2));
const {prefix,mode='transport',bytes=1024,groups=1,skuCount=10000,screen=180,warmup=60,refine=600,confirm=900,repeats=3,soak=1800}=opt;
if(!/^[a-z0-9][a-z0-9.-]{0,60}$/.test(prefix??''))throw Error('Specify a fresh prefix=...');
const rates=String(opt.rates??(mode==='transport'?'100,500,1000,2000,4000,8000,16000,32000':'10,25,50,100,200,400,800,1600')).split(',').map(Number);
if(rates.some((r,i)=>!Number.isSafeInteger(r)||r<1||(i&&r<=rates[i-1])))throw Error('rates must be increasing positive integers');
const out=path.join(dir,'results');fs.mkdirSync(out,{recursive:true});
const manifest=path.join(out,`${prefix}-suite.json`);if(fs.existsSync(manifest))throw Error('suite prefix already exists');
const results={profile:{mode,bytes,groups,skuCount,screen,warmup,refine,confirm,repeats,soak,rates},runs:[],status:'running',passRate:null,failRate:null,confirmedRate:null};
const save=()=>write(manifest,results);save();
let nextRevision=opt.revisionBase;
async function measure(label,rate,seconds){
  const name=`${prefix}-${label}-${rate}`;const execute=mode==='inventory'?inventoryRun:run;
  const row=await execute({name,mode,bytes,groups,skuCount,seconds,warmup,rate,revisionBase:nextRevision});
  if(nextRevision!==undefined)nextRevision+=100001;
  results.runs.push(row);save();return row.decision.pass;
}
try{
  for(const r of rates){if(await measure('screen',r,screen))results.passRate=r;else{results.failRate=r;break;}save();}
  if(refine>0&&results.passRate&&results.failRate){
    while(results.failRate-results.passRate>Math.max(1,results.passRate*.1)){
      const r=Math.floor((results.passRate+results.failRate)/2);
      if(await measure('refine',r,refine))results.passRate=r;else results.failRate=r;save();
    }
  }
  if(confirm>0&&results.passRate){
    const candidates=[...new Set(results.runs.filter(r=>r.decision.pass&&(!results.failRate||r.rate<results.failRate)).map(r=>r.rate))].sort((a,b)=>b-a);
    for(const r of candidates){let pass=true;for(let i=1;i<=repeats;i++){pass=await measure(`confirm-${i}`,r,confirm);if(!pass)break;}
      if(pass){results.confirmedRate=r;break;}results.failRate=Math.min(results.failRate??Infinity,r);save();
    }
  }
  if(soak>0&&results.confirmedRate)results.soakPass=await measure('soak',results.confirmedRate,soak);
  results.status=confirm>0?'completed':'screened';
}catch(e){results.status='incomplete';results.error=e.message;throw e;}finally{save();}
