import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { createHash, randomBytes } from 'node:crypto';
import { execFileSync, spawn } from 'node:child_process';

export const dir = path.dirname(fileURLToPath(import.meta.url));
export const repo = path.resolve(dir, '../..');
export const gen = path.join(dir, '.generated');
export const project = 'kafka-event-bench';
export const compose = path.join(gen, 'compose.json');
export const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
export const docker = (args, opts={}) => execFileSync('docker', args, {encoding:'utf8',maxBuffer:32*1024*1024,...opts});
export const dcArgs = args => ['compose','--project-name',project,'--file',compose,...args];
export const dc = (args, opts) => docker(dcArgs(args),opts);
export const write = (file, data) => fs.writeFileSync(file, JSON.stringify(data,null,2)+'\n');
export const read = file => JSON.parse(fs.readFileSync(file,'utf8'));
const mount = (a,b,ro=false) => `${a.replaceAll('\\','/')}:${b}${ro?':ro':''}`;
const cfgPath = path.join(gen,'credentials.json');
export function credentials(){return read(cfgPath);}
export const jaas = (u,p) => `org.apache.kafka.common.security.scram.ScramLoginModule required username="${u}" password="${p}";`;
const jarPath = svc => path.join(repo,`java/services/${svc}-service/target/${svc}-service-1.0.0-SNAPSHOT.jar`);
const hashes = file => createHash('sha256').update(fs.readFileSync(file)).digest('hex');

function init(){
  if(fs.existsSync(compose))throw Error('benchmark already initialized; use boot, or down before reinitializing');
  fs.mkdirSync(gen,{recursive:true});fs.mkdirSync(path.join(gen,'lib'),{recursive:true});fs.mkdirSync(path.join(gen,'classes'),{recursive:true});
  const passwords={broker:randomBytes(24).toString('hex'),admin:randomBytes(24).toString('hex'),client:randomBytes(24).toString('hex'),db:randomBytes(24).toString('hex')};
  write(cfgPath,passwords);
  const sec = (u) => ({'SPRING_KAFKA_PROPERTIES_SECURITY_PROTOCOL':'SASL_PLAINTEXT','SPRING_KAFKA_PROPERTIES_SASL_MECHANISM':'SCRAM-SHA-512','SPRING_KAFKA_PROPERTIES_SASL_JAAS_CONFIG':jaas(u,passwords.client)});
  const env = {KAFKA_BOOTSTRAP:'kafka:9092',TRACING_SAMPLING_PROBABILITY:'0',MANAGEMENT_TRACING_ENABLED:'false'};
  const zookeeper={image:'confluentinc/cp-zookeeper:7.5.0',cpus:.5,mem_limit:'384m',environment:{ZOOKEEPER_CLIENT_PORT:'2181',ZOOKEEPER_TICK_TIME:'2000',KAFKA_HEAP_OPTS:'-Xms64m -Xmx128m'},volumes:['zk-data:/var/lib/zookeeper/data','zk-log:/var/lib/zookeeper/log']};
  const kafka={image:'confluentinc/cp-kafka:7.5.0',cpus:2,mem_limit:'1g',depends_on:['zookeeper'],entrypoint:['/bin/bash','/scripts/broker-entrypoint.sh'],environment:{
    KAFKA_BROKER_ID:'1',KAFKA_ZOOKEEPER_CONNECT:'zookeeper:2181',KAFKA_LISTENERS:'INTERNAL://0.0.0.0:9092',KAFKA_ADVERTISED_LISTENERS:'INTERNAL://kafka:9092',KAFKA_LISTENER_SECURITY_PROTOCOL_MAP:'INTERNAL:SASL_PLAINTEXT',KAFKA_INTER_BROKER_LISTENER_NAME:'INTERNAL',KAFKA_SASL_ENABLED_MECHANISMS:'SCRAM-SHA-512',KAFKA_SASL_MECHANISM_INTER_BROKER_PROTOCOL:'SCRAM-SHA-512',KAFKA_AUTHORIZER_CLASS_NAME:'kafka.security.authorizer.AclAuthorizer',KAFKA_ALLOW_EVERYONE_IF_NO_ACL_FOUND:'false',KAFKA_AUTO_CREATE_TOPICS_ENABLE:'false',KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR:'1',KAFKA_NUM_PARTITIONS:'1',KAFKA_LOG_RETENTION_CHECK_INTERVAL_MS:'10000',KAFKA_HEAP_OPTS:'-Xms512m -Xmx512m',SCRAM_BROKER_USERNAME:'kafka-broker',SCRAM_BROKER_PASSWORD:passwords.broker,SCRAM_ADMIN_USERNAME:'kafka-admin',SCRAM_ADMIN_PASSWORD:passwords.admin},
    volumes:['kafka-data:/var/lib/kafka/data',mount(path.join(repo,'infra/kafka/broker-entrypoint.sh'),'/scripts/broker-entrypoint.sh',true)],healthcheck:{test:['CMD-SHELL','bash -c "</dev/tcp/localhost/9092"'],interval:'5s',timeout:'2s',retries:30}};
  const stageTrace=process.env.KAFKA_BENCH_STAGE_TRACE==='1';
  const driver={image:'eclipse-temurin:21-jre-alpine',cpus:2,mem_limit:'768m',environment:{BENCH_PASSWORD:passwords.client,BENCH_ADMIN_PASSWORD:passwords.admin},volumes:[mount(dir,'/bench')],working_dir:'/bench',entrypoint:['java','-Xms128m','-Xmx384m','-Dlogback.configurationFile=/bench/logback.xml','-cp','/bench/.generated/classes:/bench/.generated/lib/*','bench.KafkaBench']};
  if(stageTrace)driver.environment.BENCH_STAGE_TRACE='1';
  const elasticsearch={image:'search-read-model-es-icu:8.11.0',cpus:4,mem_limit:'2g',environment:{'discovery.type':'single-node','xpack.security.enabled':'false',ES_JAVA_OPTS:'-Xms1g -Xmx1g'},volumes:['es-data:/usr/share/elasticsearch/data'],ports:['127.0.0.1:39200:9200']};
  const search={image:'eclipse-temurin:21-jre-alpine',cpus:2,mem_limit:'1g',command:['java','-Xms256m','-Xmx512m','-jar','/app/search.jar'],environment:{...env,...sec('search-service'),ES_URIS:'http://elasticsearch:9200',SEARCH_BOOTSTRAP_INDICES:'false',SEARCH_SUGGESTIONS_REBUILD_ENABLED:'false',SEARCH_TOMBSTONE_PRODUCT_COUNT_ENABLED:'false',SEARCH_TOMBSTONE_PURGE_ENABLED:'false',CDN_BASE_URL:'http://localhost:39201/media',THUMBNAIL_PLACEHOLDER_URL:'http://localhost:39201/media/placeholder.svg'},ports:['127.0.0.1:39201:8080'],volumes:[mount(path.join(gen,'search.jar'),'/app/search.jar',true)]};
  const postgres={image:'postgres:16-alpine',cpus:3,mem_limit:'2g',environment:{POSTGRES_USER:'bench',POSTGRES_PASSWORD:passwords.db,POSTGRES_DB:'inventory_service'},command:['postgres','-c','wal_level=logical','-c','max_replication_slots=6','-c','max_wal_senders=6','-c','shared_preload_libraries=pg_stat_statements'],volumes:['db-data:/var/lib/postgresql/data']};
  if(stageTrace)postgres.command.push('-c','track_commit_timestamp=on');
  const inventory={image:'eclipse-temurin:21-jre-alpine',cpus:2,mem_limit:'1g',command:['java','-Xms256m','-Xmx512m','-jar','/app/inventory.jar'],environment:{...env,DB_URL:'jdbc:postgresql://postgres:5432/inventory_service',DB_USERNAME:'bench',DB_PASSWORD:passwords.db,WORKERS_ENABLED:'true'},ports:['127.0.0.1:39202:8080'],volumes:[mount(path.join(gen,'inventory.jar'),'/app/inventory.jar',true)]};
  const connectSec={SECURITY_PROTOCOL:'SASL_PLAINTEXT',SASL_MECHANISM:'SCRAM-SHA-512',SASL_JAAS_CONFIG:jaas('kafka-connect',passwords.client)};
  const connect={image:'debezium/connect:3.0.0.Final',cpus:1,mem_limit:'1g',ports:['127.0.0.1:39203:8083'],environment:{BOOTSTRAP_SERVERS:'kafka:9092',GROUP_ID:'bench-connect',CONFIG_STORAGE_TOPIC:'bench.connect.configs',OFFSET_STORAGE_TOPIC:'bench.connect.offsets',STATUS_STORAGE_TOPIC:'bench.connect.status',CONFIG_STORAGE_REPLICATION_FACTOR:'1',OFFSET_STORAGE_REPLICATION_FACTOR:'1',STATUS_STORAGE_REPLICATION_FACTOR:'1',CONNECT_OFFSET_STORAGE_PARTITIONS:'1',CONNECT_STATUS_STORAGE_PARTITIONS:'1',CONNECT_CONNECTOR_CLIENT_CONFIG_OVERRIDE_POLICY:'All',KAFKA_HEAP_OPTS:'-Xms256m -Xmx512m',...Object.fromEntries(['CONNECT_','CONNECT_PRODUCER_','CONNECT_CONSUMER_'].flatMap(prefix=>Object.entries(connectSec).map(([k,v])=>[prefix+k,v])))}};
  write(compose,{name:project,services:{zookeeper,kafka,driver,elasticsearch,search,postgres,inventory,connect},volumes:Object.fromEntries(['zk-data','zk-log','kafka-data','es-data','db-data'].map(n=>[n,{}]))});
}

export function driverArgs(name,args){return dcArgs(['run','--rm','--no-deps','-T','--name',name,'driver',...args]);}
export function compile(){
  if(!fs.existsSync(jarPath('search')))throw Error('Build the Search service jar before compiling the fixture');
  const builder=['run','--rm','-v',mount(dir,'/bench'),'-w','/bench/.generated','maven:3.9-eclipse-temurin-21'];
  fs.copyFileSync(jarPath('search'),path.join(gen,'driver-deps.jar'));
  docker([...builder,'jar','xf','driver-deps.jar','BOOT-INF/lib'],{stdio:'inherit'});
  const libs=path.join(gen,'BOOT-INF','lib');
  const selected=/^(kafka-clients|jackson-(annotations|core|databind)|slf4j-api|logback-(classic|core)|lz4-java|snappy-java|zstd-jni)-/;
  for(const n of fs.readdirSync(path.join(gen,'lib')))if(selected.test(n))fs.unlinkSync(path.join(gen,'lib',n));
  const deps=fs.readdirSync(libs).filter(n=>selected.test(n));
  for(const n of deps)fs.copyFileSync(path.join(libs,n),path.join(gen,'lib',n));
  const sources=['KafkaBench.java','InventoryBench.java'];
  docker([...builder,'javac','-cp','/bench/.generated/lib/*','-d','/bench/.generated/classes',...sources.map(n=>`/bench/java/${n}`)],{stdio:'inherit'});
  write(path.join(gen,'driver-build.json'),{sources:Object.fromEntries(sources.map(n=>[n,hashes(path.join(dir,'java',n))])),dependencies:Object.fromEntries(deps.map(n=>[n,hashes(path.join(gen,'lib',n))])),classes:Object.fromEntries(fs.readdirSync(path.join(gen,'classes','bench')).filter(n=>n.endsWith('.class')).map(n=>[n,hashes(path.join(gen,'classes','bench',n))]))});
}
async function boot(){
  dc(['up','-d','--wait','--wait-timeout','180','kafka'],{stdio:'inherit'});
  docker(driverArgs(`${project}-init`,['init']),{stdio:'inherit'});
  docker(driverArgs(`${project}-selftest`,['selftest']),{stdio:'inherit'});
}

export function envRecord(){
  const git = (args) => execFileSync('git',args,{cwd:repo,encoding:'utf8'}).trim();
  const limits = Object.fromEntries(Object.entries(read(compose).services).map(([name,s])=>[name,{image:s.image,cpus:s.cpus,memory:s.mem_limit}]));
  return {at:new Date().toISOString(),gitHead:git(['rev-parse','HEAD']),driver:read(path.join(gen,'driver-build.json')),docker:JSON.parse(docker(['info','--format','{"cpus":{{.NCPU}},"ramBytes":{{.MemTotal}},"version":"{{.ServerVersion}}"}'])),limits,images:JSON.parse(docker(['image','inspect',...new Set(Object.values(limits).map(v=>v.image)),'--format','{{json .Id}}']).trim().split('\n').map((s)=>s.trim()).join(',').replace(/^/,'[')+']'),
    partitions:1,replicationFactor:1,security:'SCRAM-SHA-512/ACL',producer:{acks:'all',idempotent:true,compression:'none',lingerMs:0},
    jars:Object.fromEntries(['search','inventory'].flatMap(s=>fs.existsSync(path.join(gen,`${s}.jar`))?[[s,hashes(path.join(gen,`${s}.jar`))]]:[]))};
}

export function gate(s, timeline){
  const measured=timeline.filter(x=>x.steady), lag = measured.map(x=>x.committedLag).filter(Number.isFinite);
  const tail=lag.slice(-30), head=lag.slice(0,30);
  const mean=a=>a.reduce((x,y)=>x+y,0)/Math.max(1,a.length);
  const maxReaderLag = Math.max(0,...measured.map(x=>Math.max(0,...(x.readers??[]).map(r=>x.acknowledged-r.unique))));
  const readerBacklog = measured.map(x=>Math.max(0,...(x.readers??[]).map(r=>x.acknowledged-r.unique)));
  const checks={
    workload:s.steadyAckEps>=.99*s.config.rate && s.schedulerLatenessMs.p99<=100 && (s.steadyMissed??0)===0,
    accounting:s.accountingPass, producerP99:s.producerAckMs.p99<=100,
    drain:s.drainMs<=120000, monitor:measured.length>=Math.max(1,s.config.seconds-3)&&timeline.every(x=>!x.monitorError),
    readerThroughput:s.readers.every(r=>r.steadyCompletions>=s.config.rate*s.config.seconds*.99),
    readerBacklog:mean(readerBacklog.slice(-30))-mean(readerBacklog.slice(0,30))<=Math.max(10,s.config.rate*.1),
    ...(s.es?{probes:s.es.errors===0&&s.es.pending===0&&s.es.supersededProbes===0&&s.es.publishToRealtimeGetMsUpperBound.count>0,completionP95:s.es.publishToRealtimeGetMsUpperBound.p95<=1000,completionP99:s.es.publishToRealtimeGetMsUpperBound.p99<=3000,backlog:lag.length>0&&mean(tail)-mean(head)<=Math.max(10,s.config.rate*.1)}:{})
  };
  return {pass:Object.values(checks).every(Boolean),checks,maxReaderLag,maxCommittedLag:Math.max(0,...lag),firstMeanLag:mean(head),lastMeanLag:mean(tail),steadySamples:measured.length};
}

export async function run(opt){
  const {name,mode='transport',rate,seconds=180,warmup=60,bytes=1024,groups=1,skuCount=10000}=opt;
  const retentionBytes = opt.retentionBytes ?? 768 * 1024 ** 2;
  if (!Number.isSafeInteger(retentionBytes) || retentionBytes < 1) throw Error('Invalid retentionBytes');
  const previous=mode==='search'?await latestSearchRevision():0;
  const revisionBase=opt.revisionBase??previous+1;
  if(mode==='search'&&revisionBase<=previous)throw Error(`revisionBase must exceed existing benchmark revision ${previous}`);
  if(!/^[a-z0-9][a-z0-9.-]{0,99}$/.test(name??'')||![rate,seconds,warmup,bytes,groups,skuCount,revisionBase].every(Number.isSafeInteger)||rate<1||seconds<1||warmup<0||groups<0||groups>8||skuCount<1||!['transport','search'].includes(mode))throw Error('Invalid benchmark parameters');
  const out=path.join(dir,'results',name);fs.mkdirSync(path.dirname(out),{recursive:true});fs.mkdirSync(out);
  const job={name,mode,rate,seconds,warmup,bytes,groups,skuCount,revisionBase,out:`/bench/results/${name}`};
  if (mode === 'transport') job.retentionBytes = retentionBytes;
  write(path.join(out,'environment.json'),envRecord());write(path.join(out,'job.json'),job);
  const before=mode==='search'?await searchCounters():null;
  await capture(out,name,[`/bench/results/${name}/job.json`]);
  const summary=read(path.join(out,'summary.json'));
  const timeline=readTimeline(out);
  const decision=gate(summary,timeline);
  if(mode==='search'){
    const checks=await auditSearch(job,read(path.join(out,'last-acked-by-sku.json')));write(path.join(out,'reconciliation.json'),checks);decision.checks.reconcile=checks.pass;
    const counterDelta=delta(before,await searchCounters());write(path.join(out,'search-metrics-delta.json'),counterDelta);
    decision.checks.searchErrors=!Object.entries(counterDelta).some(([k,v])=>v>0&&/invalid|ignored|status="redelivery"|status="failed"/.test(k));
    decision.pass&&=decision.checks.reconcile&&decision.checks.searchErrors;
  }
  write(path.join(out,'gate.json'),decision);
  if(mode==='transport')docker(driverArgs(`${project}-cleanup`,['delete',summary.topic]),{timeout:60000});
  const row={name,mode,rate,seconds,bytes,groups,eps:summary.steadyAckEps,p99:summary.producerAckMs.p99,readP99:summary.readers.map(r=>r.publishToReadMs.p99),esP99:summary.es?.publishToRealtimeGetMsUpperBound.p99,decision};
  console.log(JSON.stringify(row));return row;
}

async function latestSearchRevision(){
  const base='http://127.0.0.1:39200/products';
  const refresh=await fetch(`${base}/_refresh`,{method:'POST',signal:AbortSignal.timeout(10000)});
  await refresh.arrayBuffer();if(!refresh.ok)throw Error(`Search refresh HTTP ${refresh.status}`);
  const response=await fetch(`${base}/_search`,{method:'POST',headers:{'Content-Type':'application/json'},signal:AbortSignal.timeout(10000),body:JSON.stringify({size:0,query:{prefix:{sku_id:'kb-'}},aggs:{latest:{max:{field:'availability_revision'}}}})});
  if(!response.ok)throw Error(`Search fixture revisions HTTP ${response.status}`);
  const body=await response.json(),rev=body.aggregations.latest.value;
  if(!Number.isSafeInteger(rev)||rev<1)throw Error('Search fixture has no initialized benchmark revisions');
  return rev;
}

export function readTimeline(out){return fs.readFileSync(path.join(out,'timeline.jsonl'),'utf8').trim().split('\n').filter(Boolean).map(JSON.parse);}
export async function searchCounters(){
  const r=await fetch('http://127.0.0.1:39201/actuator/prometheus',{signal:AbortSignal.timeout(5000)});
  if(!r.ok)throw Error(`Search metrics HTTP ${r.status}`);
  return Object.fromEntries((await r.text()).split('\n').filter(s=>s.startsWith('search_')).map(s=>s.match(/^(\S+)\s+(\S+)/)).filter(Boolean).map(([,k,v])=>[k,Number(v)]).filter(([,v])=>Number.isFinite(v)));
}
export function delta(before,after){return Object.fromEntries(Object.entries(after).map(([k,v])=>[k,v-(before[k]??0)]));}

export async function capture(out,name,args,sampleHook=()=>({})){
  const services=dc(['ps','--status','running','--quiet']).trim().split(/\s+/).filter(Boolean);
  const inspect=()=>docker(['inspect','--format','{{.Name}} {{.State.Running}} {{.State.OOMKilled}} {{.RestartCount}} {{.State.StartedAt}}',...services]).trim().split('\n');
  if(!services.length)throw Error('Benchmark infrastructure is not running');
  const before=inspect();
  const container=`${project}-${name}`,log=fs.openSync(path.join(out,'driver.log'),'w');
  const child=spawn('docker',driverArgs(container,args),{stdio:['ignore',log,log]});
  const ended=new Promise((res,rej)=>{child.once('error',rej);child.once('exit',res);});
  let diskAbort=false;
  const sampler=setInterval(()=>{
    try{
      const broker=`${project}-kafka-1`;
      const active=dc(['ps','--status','running','--quiet']).trim().split(/\s+/).filter(Boolean);
      const stats=docker(['stats','--no-stream','--format','{{json .}}',...active],{timeout:12000}).trim().split('\n').filter(Boolean).map(s=>JSON.parse(s));
      const disk=docker(['exec',broker,'df','-Pk','/var/lib/kafka/data'],{timeout:5000}).trim().split('\n').at(-1).trim().split(/\s+/);
      const local=fs.statfsSync(repo);const hostFreeBytes=local.bavail*local.bsize;
      fs.appendFileSync(path.join(out,'resources.jsonl'),JSON.stringify({at:new Date().toISOString(),stats,kafkaFilesystemUsedPct:parseInt(disk[4],10),availableKiB:Number(disk[3]),hostFreeBytes,...sampleHook()})+'\n');
      if(parseInt(disk[4],10)>=80||Number(disk[3])<2097152||hostFreeBytes<5*1024**3){diskAbort=true;docker(['stop',container],{timeout:15000});}
    }catch(e){fs.appendFileSync(path.join(out,'resources.jsonl'),JSON.stringify({at:new Date().toISOString(),error:e.code??e.name})+'\n');}
  },15000);
  let code;try{code=await ended;}finally{clearInterval(sampler);fs.closeSync(log);}
  const after=inspect();const unchanged=JSON.stringify(before)===JSON.stringify(after)&&after.every(row=>row.split(/\s+/)[1]==='true'&&row.split(/\s+/)[2]==='false');
  write(path.join(out,'runtime-health.json'),{before,after,unchanged,driverExit:code,diskAbort});
  if(code!==0)throw Error(`driver ${name} exit=${code}; diskAbort=${diskAbort}; inspect driver.log`);
  if(!unchanged)throw Error(`runtime changed during ${name}; inspect runtime-health.json`);
}

async function auditSearch(job,lastBySku){
  const affected=lastBySku.map((seq,index)=>({seq,index})).filter(x=>x.seq>=0);let bad=0;const examples=[];
  for(let base=0;base<affected.length;base+=500){
    const subset=affected.slice(base,base+500),ids=subset.map(x=>`kb-${String(x.index).padStart(5,'0')}`);
    const result=await fetch('http://127.0.0.1:39200/products/_mget?_source_includes=availability_revision,is_in_stock,last_availability_event_id',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({ids})});
    if(!result.ok)throw Error(`search audit HTTP ${result.status}`);
    const {docs}=await result.json();
    for(let i=0;i<docs.length;i++){
      const seq=subset[i].seq,expected=job.revisionBase+Math.floor(seq/job.skuCount),s=docs[i]._source;
      const eventId=`${job.name}-${seq}`;
      if(!docs[i].found||s.availability_revision!==expected||s.is_in_stock!==(expected%2===0)||s.last_availability_event_id!==eventId){bad++;if(examples.length<10)examples.push({id:docs[i]._id,expected,actual:s?.availability_revision});}
    }
  }
  return {checked:affected.length,bad,examples,pass:affected.length>0&&bad===0};
}

export function options(args){return Object.fromEntries(args.map(x=>{const i=x.indexOf('=');if(i<1)throw Error(`Expected key=value, got ${x}`);const k=x.slice(0,i),v=x.slice(i+1);return[k,/^\d+$/.test(v)?Number(v):v];}));}
if(process.argv[1]&&path.resolve(process.argv[1])===fileURLToPath(import.meta.url)){
  const [cmd,...args]=process.argv.slice(2);
  if(cmd==='init')init();else if(cmd==='compile')compile();else if(cmd==='boot')await boot();else if(cmd==='run')await run(options(args));
  else if(cmd==='down')dc(['down','--volumes','--remove-orphans'],{stdio:'inherit'});
  else throw Error('Commands: init, compile, boot, run key=value..., down');
}
