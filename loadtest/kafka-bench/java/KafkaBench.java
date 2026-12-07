package bench;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.*;
import org.apache.kafka.common.acl.*;
import org.apache.kafka.common.resource.*;
import org.apache.kafka.common.serialization.*;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.LockSupport;
import java.util.zip.CRC32;

/** Standalone fixture. Never packaged into a production service. */
public final class KafkaBench {
    static final ObjectMapper J = new ObjectMapper();
    static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    static final class Histogram {
        final AtomicLongArray buckets = new AtomicLongArray(120002);
        final LongAdder count = new LongAdder();
        void add(double ms) { buckets.incrementAndGet((int)Math.min(120001, Math.max(0, Math.ceil(ms)))); count.increment(); }
        synchronized ObjectNode json() {
            ObjectNode n=J.createObjectNode(); long c=count.sum(); n.put("count",c);
            for(double p:new double[]{.5,.95,.99,1}) { long want=(long)Math.ceil(c*p),at=0; int v=0;
                for(;v<buckets.length();v++){at+=buckets.get(v);if(at>=want)break;}
                if(c==0)n.putNull(p==1?"max":"p"+(int)(p*100));else n.put(p==1?"max":"p"+(int)(p*100),v);
            } return n;
        }
    }
    static Properties auth(boolean admin) {
        Properties p=new Properties();p.put("bootstrap.servers","kafka:9092");
        p.put("security.protocol","SASL_PLAINTEXT");p.put("sasl.mechanism","SCRAM-SHA-512");
        p.put("sasl.jaas.config","org.apache.kafka.common.security.scram.ScramLoginModule required username=\""+(admin?"kafka-admin":System.getenv().getOrDefault("BENCH_USER","bench"))+"\" password=\""+System.getenv(admin?"BENCH_ADMIN_PASSWORD":"BENCH_PASSWORD")+"\";");
        p.put("request.timeout.ms","10000");p.put("default.api.timeout.ms","20000");return p;
    }
    static JsonNode http(String method,String url,Object body) throws Exception {
        HttpRequest.Builder b=HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30)).header("Content-Type","application/json");
        b.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(J.writeValueAsString(body)));
        HttpResponse<String> r=HTTP.send(b.build(),HttpResponse.BodyHandlers.ofString());
        if(r.statusCode()>=300)throw new IOException(method+" "+url+" "+r.statusCode()+" "+r.body().substring(0,Math.min(300,r.body().length())));
        return r.body().isBlank()?J.createObjectNode():J.readTree(r.body());
    }
    static void save(Path p,Object o)throws Exception {Files.writeString(p,J.writerWithDefaultPrettyPrinter().writeValueAsString(o));}
    static void init()throws Exception {
        try(AdminClient a=AdminClient.create(auth(true))) {
            List<UserScramCredentialUpsertion> users=new ArrayList<>();
            for(String u:List.of("bench","search-service","kafka-connect","debezium-inventory")) users.add(new UserScramCredentialUpsertion(u,new ScramCredentialInfo(ScramMechanism.SCRAM_SHA_512,4096),System.getenv("BENCH_PASSWORD").getBytes(StandardCharsets.UTF_8)));
            a.alterUserScramCredentials(new ArrayList<UserScramCredentialAlteration>(users)).all().get();
            List<AclBinding> acl=new ArrayList<>();
            for(String u:List.of("bench","search-service","kafka-connect","debezium-inventory")) {
                List<String> topics=switch(u){case "bench"->List.of("bench.","t.inventory.stock.events.v1");case "search-service"->List.of("t.product.events","t.category.events","t.catalog.control.events","t.inventory.stock.events.v1","t.review.events");case "kafka-connect"->List.of("bench.connect.");default->List.of("t.inventory.stock.events.v1","t.inventory.order.events.v1","__debezium-heartbeat.inventory-db");};
                for(String t:topics) for(AclOperation op:(u.equals("search-service")?List.of(AclOperation.READ):List.of(AclOperation.READ,AclOperation.WRITE,AclOperation.CREATE,AclOperation.DESCRIBE_CONFIGS)))
                    acl.add(new AclBinding(new ResourcePattern(ResourceType.TOPIC,t,t.endsWith(".")?PatternType.PREFIXED:PatternType.LITERAL),new AccessControlEntry("User:"+u,"*",op,AclPermissionType.ALLOW)));
                acl.add(new AclBinding(new ResourcePattern(ResourceType.GROUP,u.equals("search-service")?"search-indexer":"bench",PatternType.PREFIXED),new AccessControlEntry("User:"+u,"*",AclOperation.READ,AclPermissionType.ALLOW)));
            }
            acl.add(new AclBinding(new ResourcePattern(ResourceType.GROUP,"search-indexer",PatternType.LITERAL),new AccessControlEntry("User:bench","*",AclOperation.DESCRIBE,AclPermissionType.ALLOW)));
            acl.add(new AclBinding(new ResourcePattern(ResourceType.TOPIC,"bench.",PatternType.PREFIXED),new AccessControlEntry("User:bench","*",AclOperation.DELETE,AclPermissionType.ALLOW)));
            a.createAcls(acl).all().get();
            Set<String> existing=a.listTopics().names().get();List<NewTopic> ts=new ArrayList<>();
            for(String t:List.of("t.product.events","t.category.events","t.catalog.control.events","t.inventory.stock.events.v1","t.review.events","t.inventory.order.events.v1","__debezium-heartbeat.inventory-db")){
                if(existing.contains(t))continue;
                var topic=new NewTopic(t,1,(short)1);
                if(t.equals("t.inventory.stock.events.v1")&&"1".equals(System.getenv("BENCH_STAGE_TRACE")))
                    topic.configs(Map.of("message.timestamp.type","LogAppendTime"));
                ts.add(topic);
            }
            if(!ts.isEmpty())a.createTopics(ts).all().get();
            System.out.println("Benchmark principals, ACLs and one-partition topics ready");
        }
    }
    static final class Reader implements Runnable {
        final String topic,group;final int expected,warm;final CountDownLatch ready=new CountDownLatch(1);final BitSet seen=new BitSet();
        final AtomicLong unique=new AtomicLong(),duplicates=new AtomicLong(),invalid=new AtomicLong(),steady=new AtomicLong();
        final Histogram latency=new Histogram();volatile boolean stop=false;volatile String error=null;volatile long steadyEnd=Long.MAX_VALUE;
        Reader(String t,String g,int e,int w){topic=t;group=g;expected=e;warm=w;}
        public void run(){Properties p=auth(false);p.put("group.id",group);p.put("enable.auto.commit","false");p.put("auto.offset.reset","earliest");p.put("key.deserializer",StringDeserializer.class);p.put("value.deserializer",ByteArrayDeserializer.class);p.put("max.poll.records","2000");
            try(KafkaConsumer<String,byte[]> c=new KafkaConsumer<>(p)) {c.subscribe(List.of(topic));long commit=System.nanoTime();
                while(!stop){ConsumerRecords<String,byte[]> rs=c.poll(Duration.ofMillis(100));if(!c.assignment().isEmpty())ready.countDown();
                    for(ConsumerRecord<String,byte[]> r:rs){byte[] v=r.value();if(v==null||v.length<24){invalid.incrementAndGet();continue;}ByteBuffer b=ByteBuffer.wrap(v);int magic=b.getInt(),s=b.getInt();long sent=b.getLong(),crc=b.getLong();CRC32 check=new CRC32();check.update(v,24,v.length-24);
                        if(magic!=0x4b424e31||s<0||s>=expected||crc!=check.getValue()){invalid.incrementAndGet();continue;}
                        synchronized(seen){if(seen.get(s)){duplicates.incrementAndGet();continue;}seen.set(s);}unique.incrementAndGet();
                        if(s>=warm){latency.add((System.nanoTime()-sent)/1e6);if(System.nanoTime()<steadyEnd)steady.incrementAndGet();}
                    }
                    if(System.nanoTime()-commit>1_000_000_000L){c.commitSync();commit=System.nanoTime();}
                }c.commitSync();
            }catch(Exception e){error=e.getClass().getSimpleName()+": "+e.getMessage();ready.countDown();}
        }
        ObjectNode json(){ObjectNode n=J.createObjectNode();n.put("group",group);n.put("unique",unique.get());n.put("steadyCompletions",steady.get());n.put("duplicates",duplicates.get());n.put("invalid",invalid.get());n.put("error",error);n.set("publishToReadMs",latency.json());return n;}
    }
    record Probe(String sku,String eventId,long revision,boolean stock,long sent,boolean measured){}
    static final class EsObserver implements Runnable {
        final String es;final ConcurrentLinkedQueue<Probe> pending=new ConcurrentLinkedQueue<>();final Histogram latency=new Histogram();
        final AtomicLong complete=new AtomicLong(),superseded=new AtomicLong(),errors=new AtomicLong(),steady=new AtomicLong(),inFlight=new AtomicLong();
        final java.util.function.BiConsumer<Probe,Long> completedAt;
        volatile boolean stop;volatile long steadyEnd=Long.MAX_VALUE;
        EsObserver(String es){this(es,(probe, observedAt)->{});}
        EsObserver(String es,java.util.function.BiConsumer<Probe,Long> completedAt){this.es=es;this.completedAt=completedAt;}
        public void run(){while(!stop||!pending.isEmpty()){try{
            List<Probe> ps=new ArrayList<>();for(int i=0;i<500;i++){Probe p=pending.poll();if(p==null)break;ps.add(p);}if(ps.isEmpty()){Thread.sleep(100);continue;}
            inFlight.set(ps.size());
            ArrayNode docs=J.createArrayNode();for(Probe p:ps)docs.addObject().put("_id",p.sku()).set("_source",J.valueToTree(List.of("availability_revision","is_in_stock","last_availability_event_id")));
            JsonNode result=http("POST",es+"/products/_mget",Map.of("docs",docs));long now=System.nanoTime(),observedAt=System.currentTimeMillis();int i=0;
            for(JsonNode d:result.path("docs")){Probe p=ps.get(i++);long rev=d.path("_source").path("availability_revision").asLong(-1);
                if(rev==p.revision()&&(d.path("_source").path("is_in_stock").asBoolean()!=p.stock()||!p.eventId().equals(d.path("_source").path("last_availability_event_id").asText()))){errors.incrementAndGet();continue;}
                if(rev==p.revision()){completedAt.accept(p,observedAt);complete.incrementAndGet();if(p.measured()){latency.add((now-p.sent())/1e6);if(now<steadyEnd)steady.incrementAndGet();}}
                else if(rev>p.revision())superseded.incrementAndGet();else if((now-p.sent())/1e9<120)pending.add(p);else errors.incrementAndGet();
            }Thread.sleep(200);
        }catch(Exception e){errors.incrementAndGet();try{Thread.sleep(500);}catch(InterruptedException ignored){return;}}finally{inFlight.set(0);}}}
        long outstanding(){return pending.size()+inFlight.get();}
        ObjectNode json(){ObjectNode n=J.createObjectNode();n.put("completedProbes",complete.get());n.put("steadyCompletedProbes",steady.get());n.put("supersededProbes",superseded.get());n.put("errors",errors.get());n.put("pending",outstanding());n.set("publishToRealtimeGetMsUpperBound",latency.json());return n;}
    }
    public static void main(String[] args)throws Exception {
        if(args[0].equals("init")){init();return;}
        if(args[0].equals("inventory")){InventoryBench.run(args[1]);return;}
        if(args[0].equals("delete")){if(!args[1].startsWith("bench."))throw new IllegalArgumentException("benchmark topic only");try(AdminClient a=AdminClient.create(auth(false))){a.deleteTopics(List.of(args[1])).all().get();}return;}
        if(args[0].equals("selftest")){Histogram h=new Histogram();for(int i=1;i<=100;i++)h.add(i);if(h.json().path("p99").asInt()!=99||h.json().path("count").asInt()!=100)throw new AssertionError();System.out.println("histogram selftest passed");return;}
        JsonNode cfg=J.readTree(Path.of(args[0]).toFile());Path out=Path.of(cfg.path("out").asText());Files.createDirectories(out);
        String mode=cfg.path("mode").asText("transport"),run=cfg.path("name").asText(),topic=mode.equals("search")?"t.inventory.stock.events.v1":"bench."+run;
        int rate=cfg.path("rate").asInt(),seconds=cfg.path("seconds").asInt(),warmSeconds=cfg.path("warmup").asInt(60),groups=cfg.path("groups").asInt(1),size=cfg.path("bytes").asInt(1024),skuCount=cfg.path("skuCount").asInt(10000);
        int warm=Math.multiplyExact(rate,warmSeconds),total=Math.multiplyExact(rate,seconds+warmSeconds);long revisionBase=cfg.path("revisionBase").asLong(1);
        if(total<=0||size<24||!run.matches("[a-zA-Z0-9_.-]+"))throw new IllegalArgumentException("invalid run");
        save(out.resolve("config.json"),cfg);
        try(AdminClient admin=AdminClient.create(auth(false))) {
            if (mode.equals("transport")) {
                long retentionBytes = cfg.path("retentionBytes").asLong(768L * 1024 * 1024);
                if (retentionBytes < 1) throw new IllegalArgumentException("retentionBytes must be positive");
                Map<String, String> topicConfig = Map.of(
                        "retention.ms", "3600000", "retention.bytes", Long.toString(retentionBytes),
                        "segment.bytes", "67108864", "file.delete.delay.ms", "1000");
                admin.createTopics(List.of(new NewTopic(topic, 1, (short) 1).configs(topicConfig))).all().get();
            }
            List<Reader> readers=new ArrayList<>();List<Thread> threads=new ArrayList<>();
            if(mode.equals("transport"))for(int i=0;i<groups;i++){Reader r=new Reader(topic,"bench-"+run+"-"+i,total,warm);readers.add(r);Thread t=new Thread(r);t.setDaemon(true);threads.add(t);t.start();if(!r.ready.await(45,TimeUnit.SECONDS)||r.error!=null)throw new IllegalStateException("consumer not ready: "+r.error);}
            EsObserver observer=mode.equals("search")?new EsObserver(cfg.path("es").asText("http://elasticsearch:9200")):null;Thread esThread=null;if(observer!=null){esThread=new Thread(observer);esThread.setDaemon(true);esThread.start();}
            Properties p=auth(false);p.remove("default.api.timeout.ms");p.put("key.serializer",StringSerializer.class);p.put("value.serializer",ByteArraySerializer.class);p.put("acks","all");p.put("enable.idempotence","true");p.put("compression.type","none");p.put("linger.ms","0");p.put("batch.size","16384");p.put("buffer.memory","67108864");p.put("max.block.ms","10000");p.put("delivery.timeout.ms","30000");p.put("client.id","bench-"+run);
            AtomicLong ack=new AtomicLong(),steadyAck=new AtomicLong(),errors=new AtomicLong(),attempted=new AtomicLong(),missed=new AtomicLong(),steadyMissed=new AtomicLong();Histogram sendMs=new Histogram(),lateMs=new Histogram();BitSet acknowledged=new BitSet(total);
            byte[] template=new byte[size];new Random(20261105).nextBytes(template);CRC32 crc=new CRC32();crc.update(template,24,size-24);long checksum=crc.getValue();
            try(KafkaProducer<String,byte[]> producer=new KafkaProducer<>(p);PrintWriter timeline=new PrintWriter(Files.newBufferedWriter(out.resolve("timeline.jsonl")))) {
                producer.partitionsFor(topic);long start=System.nanoTime()+1_000_000_000L,steadyStart=start+warmSeconds*1_000_000_000L,end=steadyStart+seconds*1_000_000_000L;long wallStart=System.currentTimeMillis()+1000;
                for(Reader r:readers)r.steadyEnd=end;if(observer!=null)observer.steadyEnd=end;
                ScheduledExecutorService monitor=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r);t.setDaemon(true);return t;});
                monitor.scheduleAtFixedRate(()->{try{ObjectNode n=J.createObjectNode();long now=System.nanoTime();n.put("wallTime",Instant.now().toString());n.put("elapsedSeconds",(now-start)/1e9);n.put("steady",now>=steadyStart&&now<end);n.put("attempted",attempted.get());n.put("acknowledged",ack.get());n.put("errors",errors.get());n.put("missed",missed.get());ArrayNode rr=n.putArray("readers");for(Reader r:readers)rr.add(r.json());if(observer!=null)n.set("es",observer.json());
                    if(mode.equals("search")){Map<TopicPartition,OffsetAndMetadata> offsets=admin.listConsumerGroupOffsets("search-indexer").partitionsToOffsetAndMetadata().get(5,TimeUnit.SECONDS);TopicPartition tp=new TopicPartition(topic,0);long endOffset=admin.listOffsets(Map.of(tp,OffsetSpec.latest())).all().get(5,TimeUnit.SECONDS).get(tp).offset();n.put("endOffset",endOffset);OffsetAndMetadata o=offsets.get(tp);n.put("committedOffset",o==null?0:o.offset());n.put("committedLag",endOffset-(o==null?0:o.offset()));}
                    synchronized(timeline){timeline.println(J.writeValueAsString(n));timeline.flush();}
                }catch(Exception e){synchronized(timeline){timeline.println("{\"monitorError\":\""+e.getClass().getSimpleName()+"\"}");timeline.flush();}}},0,1,TimeUnit.SECONDS);
                int probeEvery=Math.max(1,rate/20);long byteCount=0;
                for(int s=0;s<total;s++){
                    long scheduled=start+(long)(s*(1e9/rate)),now;
                    while((now=System.nanoTime())<scheduled)LockSupport.parkNanos(Math.min(scheduled-now,1_000_000L));
                    if(now>=end) {missed.addAndGet(total-s);steadyMissed.addAndGet(total-Math.max(s,warm));break;}
                    if(now-scheduled>100_000_000L){missed.incrementAndGet();if(s>=warm)steadyMissed.incrementAndGet();continue;}
                    final boolean measured=s>=warm;final int seq=s;final long sent=System.nanoTime();if(measured)lateMs.add((sent-scheduled)/1e6);
                    byte[] value;String key;
                    if(mode.equals("transport")){value=template.clone();ByteBuffer.wrap(value).putInt(0x4b424e31).putInt(seq).putLong(sent).putLong(checksum);key=Integer.toString(seq%10000);}
                    else {String sku=String.format("kb-%05d",s%skuCount);long revision=revisionBase+s/skuCount;boolean stock=(revision%2)==0;String stamp=Instant.now().toString();Map<String,Object> ev=new LinkedHashMap<>();ev.put("specversion","1.0");ev.put("id",run+"-"+s);ev.put("type","com.ecommerce.inventory.sku-availability.changed.v1");ev.put("source","/services/inventory");ev.put("subject","sku-availability/"+sku);ev.put("time",stamp);ev.put("datacontenttype","application/json");ev.put("dataschema","/contracts/events/inventory/v1/schemas/sku-availability-changed.schema.json");ev.put("correlationid",run);ev.put("causationid",run+"-action-"+s);ev.put("sequence",revisionBase*skuCount+s);ev.put("aggregatetype","sku-availability");ev.put("aggregateid",sku);ev.put("aggregaterevision",revision);ev.put("data",Map.of("sku_id",sku,"is_in_stock",stock,"availability_revision",revision,"observed_at",stamp));value=J.writeValueAsBytes(ev);key=sku;if(s%probeEvery==0)observer.pending.add(new Probe(sku,run+"-"+s,revision,stock,sent,measured));}
                    byteCount+=value.length;attempted.incrementAndGet();
                    ProducerRecord<String,byte[]> record=new ProducerRecord<>(topic,key,value);
                    if(mode.equals("search")){
                        record.headers().add("id",(run+"-"+s).getBytes(StandardCharsets.UTF_8));
                        record.headers().add("ce_type","com.ecommerce.inventory.sku-availability.changed.v1".getBytes(StandardCharsets.UTF_8));
                        record.headers().add("ce_sequence",Long.toString(revisionBase*skuCount+s).getBytes(StandardCharsets.UTF_8));
                    }
                    try{producer.send(record,(metadata,error)->{if(error!=null)errors.incrementAndGet();else{ack.incrementAndGet();synchronized(acknowledged){acknowledged.set(seq);}if(measured){sendMs.add((System.nanoTime()-sent)/1e6);if(System.nanoTime()<end)steadyAck.incrementAndGet();}}});}catch(Exception e){errors.incrementAndGet();}
                }
                while(System.nanoTime()<end)LockSupport.parkNanos(1_000_000L);
                long injectionStopped=System.nanoTime();producer.flush();long drainDeadline=injectionStopped+120_000_000_000L;
                while(System.nanoTime()<drainDeadline){boolean done=true;for(Reader r:readers)if(r.unique.get()<ack.get())done=false;if(observer!=null&&(observer.outstanding()!=0||lag(admin,topic)!=0))done=false;if(done)break;Thread.sleep(200);}
                long drainMs=(System.nanoTime()-injectionStopped)/1_000_000;for(Reader r:readers)r.stop=true;for(Thread t:threads)t.join(15000);if(observer!=null){observer.stop=true;esThread.join(5000);if(esThread.isAlive())esThread.interrupt();}
                monitor.shutdownNow();monitor.awaitTermination(10,TimeUnit.SECONDS);
                ObjectNode result=J.createObjectNode();result.set("config",cfg);result.put("topic",topic);result.put("startedAt",Instant.ofEpochMilli(wallStart).toString());result.put("steadyStartedAt",Instant.ofEpochMilli(wallStart+warmSeconds*1000L).toString());result.put("steadyEndedAt",Instant.ofEpochMilli(wallStart+(warmSeconds+seconds)*1000L).toString());result.put("planned",total);result.put("attempted",attempted.get());result.put("missed",missed.get());result.put("acknowledged",ack.get());result.put("errors",errors.get());result.put("physicalPayloadBytes",byteCount);result.put("steadyAcknowledged",steadyAck.get());result.put("steadyAckEps",steadyAck.get()/(double)seconds);result.put("drainMs",drainMs);result.set("producerAckMs",sendMs.json());result.set("schedulerLatenessMs",lateMs.json());ArrayNode rr=result.putArray("readers");for(Reader r:readers)rr.add(r.json());if(observer!=null)result.set("es",observer.json());
                ObjectNode metrics=J.createObjectNode();producer.metrics().forEach((k,v)->{if(k.group().equals("producer-metrics")&&Set.of("record-retry-total","record-error-total","bufferpool-wait-time-total","buffer-available-bytes","request-latency-avg","request-latency-max").contains(k.name())&&v.metricValue()instanceof Number number&&Double.isFinite(number.doubleValue()))metrics.put(k.name(),number.doubleValue());});result.set("producerMetrics",metrics);
                result.put("steadyMissed",steadyMissed.get());
                boolean accounting=ack.get()==attempted.get()&&errors.get()==0&&attempted.get()+missed.get()==total;for(Reader r:readers)accounting&=r.unique.get()==ack.get()&&r.invalid.get()==0&&r.duplicates.get()==0&&r.error==null;
                if(observer!=null){int[] lastBySku=new int[skuCount];Arrays.fill(lastBySku,-1);synchronized(acknowledged){for(int s=acknowledged.nextSetBit(0);s>=0;s=acknowledged.nextSetBit(s+1))lastBySku[s%skuCount]=s;}save(out.resolve("last-acked-by-sku.json"),lastBySku);}
                result.put("accountingPass",accounting);save(out.resolve("summary.json"),result);System.out.println(J.writeValueAsString(result));
            }
        }
    }
    record SearchOffsets(Long committed, long end, long observedAtMs) {
        long lag() {return end-(committed==null?0:committed);}
    }
    static SearchOffsets searchOffsets(AdminClient admin,String topic)throws Exception {
        TopicPartition tp=new TopicPartition(topic,0);
        OffsetAndMetadata offset=admin.listConsumerGroupOffsets("search-indexer").partitionsToOffsetAndMetadata().get(5,TimeUnit.SECONDS).get(tp);
        long observedAt=System.currentTimeMillis();
        long end=admin.listOffsets(Map.of(tp,OffsetSpec.latest())).all().get(5,TimeUnit.SECONDS).get(tp).offset();
        return new SearchOffsets(offset==null?null:offset.offset(),end,observedAt);
    }
    static long lag(AdminClient admin,String topic)throws Exception {
        return searchOffsets(admin,topic).lag();
    }
}
