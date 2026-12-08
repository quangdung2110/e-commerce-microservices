import fs from 'node:fs';
import path from 'node:path';
import {fileURLToPath} from 'node:url';
import {createHash} from 'node:crypto';
import {gunzipSync} from 'node:zlib';
import {capture,delta,dir,envRecord,gen,options,read,readTimeline,searchCounters,write} from './bench.mjs';
import {getJson,sql,urls} from './pipeline.mjs';

const qty = 'coalesce(s.available_to_sell,0)';
const slot = 'inventory_published_slot';
const fixtureWarehouse='kafka-bench-wh';
const initialSql=`SELECT json_agg(${qty}=1 ORDER BY a.sku_id) FROM sku_availability_state a
  LEFT JOIN stock_position s ON s.sku_id=a.sku_id AND s.warehouse_id='${fixtureWarehouse}'
  WHERE a.sku_id LIKE 'inv-%';`;

function inventoryQueues(){
  return JSON.parse(sql(`SELECT json_build_object(
    'dirty',(SELECT count(*) FROM sku_availability_dirty),
    'dirtyOldestSeconds',(SELECT coalesce(extract(epoch FROM (now()-min(first_marked_at))),0) FROM sku_availability_dirty),
    'unsequenced',(SELECT count(*) FROM outbox_event WHERE sequence IS NULL),
    'unsequencedOldestSeconds',(SELECT coalesce(extract(epoch FROM (now()-min(created_at))),0) FROM outbox_event WHERE sequence IS NULL),
    'retainedWalBytes',(SELECT pg_wal_lsn_diff(pg_current_wal_lsn(),restart_lsn) FROM pg_replication_slots WHERE slot_name='${slot}'),
    'unconfirmedWalBytes',(SELECT pg_wal_lsn_diff(pg_current_wal_lsn(),confirmed_flush_lsn) FROM pg_replication_slots WHERE slot_name='${slot}'),
    'slotActive',(SELECT active FROM pg_replication_slots WHERE slot_name='${slot}'))`));
}

function stageTrace(name, output, timeline) {
  const samples=read(path.join(output,'stage-samples.json'));
  const projected=read(path.join(output,'projection-samples.json'));
  const tracksDbCommit=sql('SHOW track_commit_timestamp')==='on';
  const committed=tracksDbCommit?JSON.parse(sql(`SELECT coalesce(json_object_agg(e.event_id,json_build_object(
    'sourceCommitAtMs',floor(extract(epoch FROM pg_xact_commit_timestamp(m.xmin))*1000)::bigint,
    'outboxCommitAtMs',floor(extract(epoch FROM pg_xact_commit_timestamp(e.xmin))*1000)::bigint
    )), '{}'::json)
    FROM published_event e JOIN stock_movement m ON m.command_id=e.payload->>'correlationid'
    WHERE e.payload->>'correlationid' LIKE '${name}-%'`)):{};
  return samples.map(sample=>{
    const observed=timeline.find(point=>point.committedOffset>sample.offset);
    return {...sample,
      sourceCommitAtMs:committed[sample.eventId]?.sourceCommitAtMs??null,
      outboxCommitAtMs:committed[sample.eventId]?.outboxCommitAtMs??null,
      brokerAppendAtMs:sample.timestampType==='LogAppendTime'?sample.recordTimestampMs:null,
      consumerCommitObservedAtMs:observed?.commitObservedAtMs??null,
      projectionObservedAtMs:projected[sample.eventId]??null};
  });
}

async function reconcile(name,s,expectedStock){
  const where=`payload->>'correlationid' LIKE '${name}-%'`;
  const source=JSON.parse(sql(`SELECT json_build_object(
    'commands',(SELECT count(*) FROM command_execution WHERE caller_namespace='admin' AND result='ACCEPTED' AND correlation_id LIKE '${name}-%'),
    'movements',(SELECT count(*) FROM stock_movement WHERE command_id LIKE '${name}-%'),
    'published',(SELECT count(*) FROM published_event WHERE ${where}),
    'publishedMd5',(SELECT md5(coalesce(string_agg(event_id::text,',' ORDER BY event_id),'')) FROM published_event WHERE ${where}),
    'unsequenced',(SELECT count(*) FROM outbox_event WHERE sequence IS NULL),
    'dirty',(SELECT count(*) FROM sku_availability_dirty))`));
  const file=path.join(dir,'results',name,'event-ids.txt.gz');
  const ids=gunzipSync(fs.readFileSync(file)).toString('utf8').trim().split('\n').filter(Boolean).sort();
  const kafkaMd5=createHash('md5').update(ids.join(',')).digest('hex');
  const state=JSON.parse(sql(`WITH last_event AS (
      SELECT DISTINCT ON (sku_id) sku_id,event_id FROM published_event WHERE ${where} ORDER BY sku_id,sequence DESC
    ) SELECT json_agg(json_build_array(a.sku_id,${qty},a.is_in_stock,a.availability_revision,e.event_id) ORDER BY a.sku_id)
    FROM sku_availability_state a LEFT JOIN last_event e ON e.sku_id=a.sku_id
    LEFT JOIN stock_position s ON s.sku_id=a.sku_id AND s.warehouse_id='${fixtureWarehouse}' WHERE a.sku_id LIKE 'inv-%'`));
  let stockMismatches=0,projectionMismatches=0,projectionChecked=0;const examples=[];
  for(let i=0;i<state.length;i++){
    const [sku,quantity,stock]=state[i],expected=expectedStock[i];
    if(stock!==expected||quantity!==Number(expected)){
      stockMismatches++;if(examples.length<12)examples.push({sku,expected,stock,quantity});
    }
  }
  const changed=state.filter(x=>x[4]!=null);
  for(let start=0;start<changed.length;start+=500){
    const subset=changed.slice(start,start+500);
    const {docs}=await getJson(`${urls.es}/products/_mget?_source_includes=availability_revision,is_in_stock,last_availability_event_id`,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({ids:subset.map(x=>x[0])})});
    for(let i=0;i<subset.length;i++){
      const [sku,,stock,revision,id]=subset[i],doc=docs[i];projectionChecked++;
      if(!doc?.found||doc._id!==sku||doc._source.availability_revision!==revision||doc._source.is_in_stock!==stock||doc._source.last_availability_event_id!==id){
        projectionMismatches++;if(examples.length<12)examples.push({sku,expected:{stock,revision,id},actual:doc?._source??null});
      }
    }
  }
  const countsMatch=source.commands===s.accepted&&source.movements===s.accepted&&source.published===s.uniqueKafkaEvents&&ids.length===s.uniqueKafkaEvents;
  return {source,kafkaMd5,kafkaIds:ids.length,countsMatch,stockChecked:state.length,stockMismatches,projectionChecked,projectionMismatches,examples,
    pass:countsMatch&&source.publishedMd5===kafkaMd5&&stockMismatches===0&&projectionMismatches===0&&source.unsequenced===0&&source.dirty===0};
}

const mean=a=>a.reduce((x,y)=>x+y,0)/Math.max(1,a.length);
function backlog(samples,key,rate){
  const nums=samples.map(x=>x[key]).filter(Number.isFinite),width=Math.min(30,Math.floor(nums.length/3));
  const head=mean(nums.slice(0,width)),tail=mean(nums.slice(-width));
  return {head,tail,max:Math.max(0,...nums),pass:width>0&&tail-head<=Math.max(10,rate*.1)};
}

export async function inventoryRun(opt){
  const {name,rate,seconds=180,warmup=60}=opt;
  if(!/^[a-z0-9][a-z0-9.-]{14,90}$/.test(name??'')||![rate,seconds,warmup].every(Number.isSafeInteger)||rate<1||seconds<1||warmup<0)throw Error('Invalid Inventory benchmark run options');
  const {skuCount}=read(path.join(gen,'fixture.json'));
  const queues=inventoryQueues();if(queues.dirty||queues.unsequenced)throw Error('Inventory must drain before the next candidate');
  const initialStock=JSON.parse(sql(initialSql));
  if(initialStock?.length!==skuCount)throw Error('Inventory fixture missing');
  const output=path.join(dir,'results',name);fs.mkdirSync(path.dirname(output),{recursive:true});fs.mkdirSync(output);
  const job={name,rate,seconds,warmup,skuCount,initialStock,out:`/bench/results/${name}`};
  write(path.join(output,'job.json'),job);write(path.join(output,'environment.json'),envRecord());
  const before=await searchCounters();
  await capture(output,name,['inventory',`/bench/results/${name}/job.json`],()=>({inventory:inventoryQueues()}));
  const s=read(path.join(output,'summary.json'));
  const reconciliation=await reconcile(name,s,read(path.join(output,'stock-after-accepted-actions.json')));write(path.join(output,'reconciliation.json'),reconciliation);
  const counterDelta=delta(before,await searchCounters());write(path.join(output,'search-metrics-delta.json'),counterDelta);
  const timeline=readTimeline(output),steady=timeline.filter(x=>x.steady);
  if(read(path.join(gen,'compose.json')).services.driver.environment.BENCH_STAGE_TRACE==='1'){
    write(path.join(output,'stage-trace.json'),stageTrace(name,output,timeline));
  }
  const checkedBacklog=Object.fromEntries(['pendingHttp','awaitingKafka','committedLag'].map(k=>[k,backlog(steady,k,rate)]));
  const es=s.es.publishToRealtimeGetMsUpperBound;
  const checks={
    workload:s.steadyActionEps>=rate*.99&&s.schedulerLatenessMs.p99<=100&&s.steadyMissed===0,
    kafkaThroughput:s.steadyKafkaEps>=rate*.99,
    accounting:s.attempted+s.missed===s.planned&&s.accepted===s.attempted&&s.errors===0&&s.uniqueKafkaEvents===s.accepted&&s.invalidKafkaRecords===0&&s.duplicateKafkaRecords===0,
    reconcile:reconciliation.pass,drain:s.drained&&s.drainMs<=120000,
    monitor:steady.length>=Math.max(1,seconds-3)&&!timeline.some(x=>x.monitorError),
    health:!s.consumerError&&!s.connectorFailed&&!Object.entries(counterDelta).some(([k,v])=>v>0&&/invalid|ignored|status="redelivery"|status="failed"/.test(k)),
    backlog:Object.values(checkedBacklog).every(x=>x.pass),
    latency:es.count>0&&es.p95<=2000&&es.p99<=5000&&s.es.errors===0&&s.es.pending===0&&s.es.supersededProbes===0
  };
  const decision={pass:Object.values(checks).every(Boolean),checks,backlog:checkedBacklog,sloMs:{p95:2000,p99:5000}};
  write(path.join(output,'gate.json'),decision);
  const row={name,mode:'inventory',rate,seconds,eps:s.steadyKafkaEps,uniqueEps:s.steadyUniqueKafkaEps,actions:s.steadyActionEps,p99:s.es.publishToRealtimeGetMsUpperBound.p99,decision};
  console.log(JSON.stringify(row));return row;
}

if(process.argv[1]&&path.resolve(process.argv[1])===fileURLToPath(import.meta.url))await inventoryRun(options(process.argv.slice(2)));
