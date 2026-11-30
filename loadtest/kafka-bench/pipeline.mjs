import fs from 'node:fs';
import path from 'node:path';
import {fileURLToPath} from 'node:url';
import {createHash} from 'node:crypto';
import {dc,dir,docker,gen,jaas,repo,project,credentials,sleep,write,read} from './bench.mjs';

const hash=file=>createHash('sha256').update(fs.readFileSync(file)).digest('hex');
const volume=(from,to)=>`${from.replaceAll('\\','/')}:${to}`;
export const sources = ['search','inventory'];
export const urls = {search:'http://127.0.0.1:39201',es:'http://127.0.0.1:39200',inventory:'http://127.0.0.1:39202',connect:'http://127.0.0.1:39203'};
export function sql(query){return dc(['exec','-T','postgres','psql','-X','-v','ON_ERROR_STOP=1','-U','bench','-d','inventory_service','-At'],{input:query,timeout:30000}).trim();}
export async function getJson(url,options={}){
  const response=await fetch(url,{signal:AbortSignal.timeout(10000),...options});
  if(!response.ok)throw Error(`${new URL(url).pathname} HTTP ${response.status}`);
  return response.json();
}
async function until(label,check,seconds=180){const end=Date.now()+seconds*1000;let problem;
  while(Date.now()<end){try{if(await check()){console.log(`${label} ready`);return;}}catch(e){problem=e.message;}await sleep(2000);}
  throw Error(`${label} did not become ready in ${seconds}s: ${problem??''}`);
}
function manifest(svc){const root=path.join(repo,'java','services',`${svc}-service`),result={};
  function walk(folder){for(const e of fs.readdirSync(folder,{withFileTypes:true})){const file=path.join(folder,e.name);if(e.isDirectory())walk(file);else result[path.relative(root,file).replaceAll('\\','/')]=hash(file);}}
  walk(path.join(root,'src','main'));result['pom.xml']=hash(path.join(root,'pom.xml'));return result;
}
function build(){
  for(const svc of sources){
    const before=manifest(svc),m2=svc==='search'?'search-service-mvn-repo':'inventory-mvn-repo';
    const args=['run','--rm','-v',volume(repo,'/repo'),'-v',`${m2}:/root/.m2`,'-w',`/repo/java/services/${svc}-service`,'maven:3.9-eclipse-temurin-21','mvn','-B','-q','-Dmaven.test.skip=true','-Dos.detected.classifier=linux-x86_64','clean','package'];
    console.log(`Building current ${svc} source`);
    docker(args,{stdio:'inherit'});
    if(JSON.stringify(manifest(svc))!==JSON.stringify(before))throw Error(`${svc} source changed during build`);
    const target=path.join(gen,`${svc}.jar`);
    fs.copyFileSync(path.join(repo,`java/services/${svc}-service/target/${svc}-service-1.0.0-SNAPSHOT.jar`),target);
    write(path.join(gen,`${svc}-source.json`),{jarSha256:hash(target),files:before});
  }
}
function verifySource(svc){const recorded=read(path.join(gen,`${svc}-source.json`));
  if(recorded.jarSha256!==hash(path.join(gen,`${svc}.jar`))||JSON.stringify(recorded.files)!==JSON.stringify(manifest(svc)))throw Error(`${svc} benchmark build does not match the current source`);
}
async function startSearch(count){
  verifySource('search');
  dc(['up','-d','elasticsearch'],{stdio:'inherit'});
  await until('Elasticsearch',async()=>['green','yellow'].includes((await getJson(`${urls.es}/_cluster/health`)).status));
  docker(['run','--rm','--network',`${project}_default`,'-v',volume(repo,'/repo:ro'),'python:3.12-alpine','python','-I','/repo/loadtest/kafka-bench/seed-search.py',String(count)],{stdio:'inherit'});
  dc(['up','-d','search'],{stdio:'inherit'});
  await until('Search Kafka readiness',async()=>(await getJson(`${urls.search}/actuator/health/readiness`)).status==='UP');
  await until('Product cards projection',async()=>{
    const response=await fetch(`${urls.search}/api/v2/search/products?size=1&in_stock=false`,{signal:AbortSignal.timeout(5000)});
    await response.arrayBuffer();return response.ok;
  });
  write(path.join(gen,'fixture.json'),{skuCount:count,skuPrefixes:['kb','inv'],seed:20261105,createdAt:new Date().toISOString()});
}
async function startInventory(){
  verifySource('inventory');const {skuCount}=read(path.join(gen,'fixture.json'));
  dc(['up','-d','postgres'],{stdio:'inherit'});
  await until('Inventory database',()=>sql('SELECT 1')==='1');
  dc(['up','-d','inventory','connect'],{stdio:'inherit'});
  await until('Inventory',async()=>(await getJson(`${urls.inventory}/actuator/health/readiness`)).status==='UP');
  await until('Kafka Connect',async()=>Array.isArray(await getJson(`${urls.connect}/connectors`)));
  const fixture=`
    INSERT INTO warehouse (warehouse_id,name,address,is_active,operational_state,fulfillment_priority,revision,created_at,updated_at)
      VALUES ('kafka-bench-wh','Kafka Benchmark','{"line1":"Synthetic","locality":"Test","country_code":"VN"}',true,'NORMAL',0,1,now(),now())
      ON CONFLICT DO NOTHING;
    INSERT INTO sku_availability_state (sku_id,is_in_stock,availability_revision,evaluated_at)
      SELECT 'inv-'||lpad(i::text,5,'0'),false,1,now() FROM generate_series(0,${skuCount-1}) i ON CONFLICT DO NOTHING;
    INSERT INTO search_projection_readiness (sku_id,catalog_revision,registered_at)
      SELECT 'inv-'||lpad(i::text,5,'0'),1,now() FROM generate_series(0,${skuCount-1}) i ON CONFLICT DO NOTHING;
  `;
  sql(fixture);
  const template=read(path.join(repo,'java/services/inventory-service/src/main/resources/kafka/debezium-connector-inventory-outbox.json'));
  const p=credentials();
  Object.assign(template.config,{'database.hostname':'postgres','database.port':'5432','database.user':'bench','database.password':p.db,'database.dbname':'inventory_service','producer.override.sasl.jaas.config':jaas('debezium-inventory',p.client)});
  await getJson(`${urls.connect}/connectors/${template.name}/config`,{method:'PUT',headers:{'Content-Type':'application/json'},body:JSON.stringify(template.config)});
  await until('Inventory CDC',async()=>{const s=await getJson(`${urls.connect}/connectors/${template.name}/status`);return s.connector.state==='RUNNING'&&s.tasks.length===1&&s.tasks.every(t=>t.state==='RUNNING');});
}

if(process.argv[1]&&path.resolve(process.argv[1])===fileURLToPath(import.meta.url)){
  const [cmd,count='10000']=process.argv.slice(2);
  if(cmd==='build')build();
  else if(cmd==='search'){const n=Number(count);if(!Number.isSafeInteger(n)||n<1||n>50000)throw Error('fixture count out of range');await startSearch(n);}
  else if(cmd==='inventory')await startInventory();
  else throw Error('Commands: build, search [sku count], inventory');
}
