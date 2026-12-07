package bench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.LockSupport;
import java.util.zip.GZIPOutputStream;

/** Open-loop, real Inventory API -> projector -> sequencer -> CDC -> Kafka -> Search. */
final class InventoryBench {
    static final String TOPIC="t.inventory.stock.events.v1";
    static final String TYPE="com.ecommerce.inventory.sku-availability.changed.v1";
    static final String API="http://inventory:8080/api/v1/admin/inventory/stock-adjustments";
    static final String CONNECT="http://connect:8083/connectors/inventory-outbox-connector/status";
    static final String ES="http://elasticsearch:9200";
    static final String PREFIX="inv-";
    static final long NS=1_000_000_000L;
    static String sku(int i){return PREFIX+String.format(Locale.ROOT,"%05d",i);}
    final JsonNode cfg;
    final Path out;
    final String run;
    final int rate,seconds,warmup,total,warm,skuCount,probeEvery;
    final AtomicLongArray sent;
    final AtomicIntegerArray busy,stockBySku,expectedForAction;
    final String[] skus;
    final BitSet events=new BitSet();
    final AtomicLong attempted=new AtomicLong(),missed=new AtomicLong(),steadyMissed=new AtomicLong(),accepted=new AtomicLong(),errors=new AtomicLong(),seen=new AtomicLong(),invalid=new AtomicLong(),duplicates=new AtomicLong(),physical=new AtomicLong(),steadyPhysical=new AtomicLong(),steadyUnique=new AtomicLong(),steadyAccepted=new AtomicLong(),kafkaBytes=new AtomicLong();
    final AtomicInteger pending=new AtomicInteger();
    final KafkaBench.Histogram requestLatency=new KafkaBench.Histogram(),late=new KafkaBench.Histogram(),apiToKafka=new KafkaBench.Histogram(),eventToKafka=new KafkaBench.Histogram();
    record StageSample(String commandId, String eventId, long offset,
                       String timestampType, long recordTimestampMs, long tapObservedAtMs) {}
    final List<StageSample> stageSamples=new ArrayList<>();
    final ConcurrentHashMap<String,Long> projectionObservedAt=new ConcurrentHashMap<>();
    final KafkaBench.EsObserver es=new KafkaBench.EsObserver(ES,(probe, observedAt)->{
        if(probe.measured())projectionObservedAt.put(probe.eventId(),observedAt);
    });
    final CountDownLatch ready=new CountDownLatch(1);
    final ConcurrentHashMap<String,LongAdder> statuses=new ConcurrentHashMap<>();
    volatile boolean stop=false;
    volatile String consumerError=null,firstError=null;
    volatile long begin,end,steadyFromWall,steadyToWall,fromOffset=-1,untilOffset=-1;
    InventoryBench(JsonNode cfg){
        this.cfg=cfg;out=Path.of(cfg.path("out").asText());run=cfg.path("name").asText();rate=cfg.path("rate").asInt();seconds=cfg.path("seconds").asInt();warmup=cfg.path("warmup").asInt();skuCount=cfg.path("skuCount").asInt();
        warm=Math.multiplyExact(rate,warmup);total=Math.multiplyExact(rate,warmup+seconds);probeEvery=Math.max(1,rate/20);
        if(total<1||total>5_000_000||skuCount<1||cfg.path("initialStock").size()!=skuCount||!run.matches("[a-z0-9][a-z0-9.-]+"))throw new IllegalArgumentException("invalid inventory config");
        sent=new AtomicLongArray(total);busy=new AtomicIntegerArray(skuCount);stockBySku=new AtomicIntegerArray(skuCount);expectedForAction=new AtomicIntegerArray(total);skus=new String[skuCount];
        for(int i=0;i<skuCount;i++){stockBySku.set(i,cfg.path("initialStock").get(i).asBoolean()?1:0);skus[i]=sku(i);}
    }
    void skip(int seq){missed.incrementAndGet();if(seq>=warm)steadyMissed.incrementAndGet();}
    void consume(){
        Properties p=KafkaBench.auth(false);p.put("group.id","bench-inventory-tap");p.put("enable.auto.commit","false");p.put("key.deserializer",StringDeserializer.class);p.put("value.deserializer",StringDeserializer.class);p.put("max.poll.records","2000");
        try(KafkaConsumer<String,String> consumer=new KafkaConsumer<>(p);PrintWriter ids=new PrintWriter(new BufferedWriter(new OutputStreamWriter(new GZIPOutputStream(Files.newOutputStream(out.resolve("event-ids.txt.gz"))),StandardCharsets.UTF_8)))){
            TopicPartition tp=new TopicPartition(TOPIC,0);consumer.assign(List.of(tp));consumer.seekToEnd(List.of(tp));fromOffset=consumer.position(tp);untilOffset=fromOffset;ready.countDown();
            while(!stop){
                for(ConsumerRecord<String,String> r:consumer.poll(Duration.ofMillis(100))){
                    untilOffset=r.offset()+1;
                    JsonNode event=KafkaBench.J.readTree(r.value());String correlation=event.path("correlationid").asText();
                    if(!correlation.startsWith(run+"-"))continue;
                    long observed=System.nanoTime();boolean inSteady=begin!=0&&observed>=begin+warmup*NS&&observed<end;
                    physical.incrementAndGet();if(inSteady)steadyPhysical.incrementAndGet();
                    int seq;try{seq=Integer.parseInt(correlation.substring(run.length()+1));}catch(NumberFormatException ex){invalid.incrementAndGet();continue;}
                    String id=event.path("id").asText(),key=event.path("data").path("sku_id").asText();long revision=event.path("data").path("availability_revision").asLong(0);
                    boolean stock=event.path("data").path("is_in_stock").asBoolean();
                    if(seq<0||seq>=total||sent.get(seq)==0||id.isBlank()||!TYPE.equals(event.path("type").asText())||!skus[seq%skuCount].equals(key)||!key.equals(r.key())||revision<2||stock!=(expectedForAction.get(seq)==1)){invalid.incrementAndGet();continue;}
                    if(events.get(seq)){duplicates.incrementAndGet();continue;}events.set(seq);
                    long now=System.nanoTime();ids.println(id);seen.incrementAndGet();kafkaBytes.addAndGet(r.serializedValueSize());
                    if(inSteady)steadyUnique.incrementAndGet();
                    if(seq>=warm){apiToKafka.add((now-sent.get(seq))/1e6);eventToKafka.add(Math.max(0,r.timestamp()-Instant.parse(event.path("time").asText()).toEpochMilli()));}
                    if(seq%probeEvery==0){
                        if(seq>=warm)stageSamples.add(new StageSample(correlation,id,r.offset(),
                                r.timestampType().toString(),r.timestamp(),System.currentTimeMillis()));
                        es.pending.add(new KafkaBench.Probe(key,id,revision,stock,sent.get(seq),seq>=warm));
                    }
                }
            }
        }catch(Exception e){consumerError=e.getClass().getSimpleName()+": "+e.getMessage();ready.countDown();}
    }
    void send(int seq,long scheduled){
        int i=seq%skuCount;
        if(pending.get()>=256||!busy.compareAndSet(i,0,1)){skip(seq);return;}
        boolean stock=stockBySku.get(i)==0;String corr=run+"-"+seq;expectedForAction.set(seq,stock?1:0);
        long at=System.nanoTime();sent.set(seq,at);if(seq>=warm)late.add((at-scheduled)/1e6);
        pending.incrementAndGet();attempted.incrementAndGet();
        try{
            Map<String,Object> body=Map.of("warehouse_id","kafka-bench-wh","sku_id",skus[i],"direction",stock?"INCREASE":"DECREASE","quantity",1,"adjustment_case_id",run,"adjustment_line_id",Integer.toString(seq),"reason",stock?"COUNT_GAIN":"COUNT_LOSS","evidence_reference","benchmark/"+corr);
            HttpRequest request=HttpRequest.newBuilder(URI.create(API)).timeout(Duration.ofSeconds(10))
                .header("Content-Type","application/json").header("X-User-Id","kafka-bench-admin").header("X-User-Roles","ADMIN")
                .header("X-Request-Id",corr).header("X-Correlation-ID",corr).header("X-Causation-ID",corr).header("Idempotency-Key",corr)
                .POST(HttpRequest.BodyPublishers.ofString(KafkaBench.J.writeValueAsString(body))).build();
            KafkaBench.HTTP.sendAsync(request,HttpResponse.BodyHandlers.ofString()).whenComplete((resp,failure)->{
                try{
                    if(failure!=null)throw new IOException(failure.getClass().getSimpleName());
                    int status=resp.statusCode();statuses.computeIfAbsent(Integer.toString(status),k->new LongAdder()).increment();
                    if(status<200||status>=300)throw new IOException("HTTP "+status+" "+resp.body().substring(0,Math.min(300,resp.body().length())));
                    JsonNode response=KafkaBench.J.readTree(resp.body());if(response.path("movement_id").asText().isBlank())throw new IOException("Accepted response without movement ID");
                    stockBySku.set(i,stock?1:0);accepted.incrementAndGet();if(seq>=warm){requestLatency.add((System.nanoTime()-at)/1e6);if(System.nanoTime()<end)steadyAccepted.incrementAndGet();}
                }catch(Exception ex){errors.incrementAndGet();if(firstError==null)firstError=ex.getMessage();}
                finally{busy.set(i,0);pending.decrementAndGet();}
            });
        }catch(Exception ex){errors.incrementAndGet();if(firstError==null)firstError=ex.getMessage();busy.set(i,0);pending.decrementAndGet();}
    }
    ObjectNode point(AdminClient a)throws Exception {
        long now=System.nanoTime();ObjectNode n=KafkaBench.J.createObjectNode();n.put("wallTime",Instant.now().toString());n.put("elapsedSeconds",(now-begin)/1e9);n.put("steady",now>=begin+warmup*NS&&now<end);
        n.put("attempted",attempted.get());n.put("accepted",accepted.get());n.put("errors",errors.get());n.put("missed",missed.get());n.put("pendingHttp",pending.get());n.put("uniqueKafka",seen.get());n.put("awaitingKafka",Math.max(0,accepted.get()-seen.get()));n.put("physicalKafka",physical.get());
        var offsets=KafkaBench.searchOffsets(a,TOPIC);
        n.put("committedOffset",offsets.committed());n.put("endOffset",offsets.end());
        n.put("commitObservedAtMs",offsets.observedAtMs());n.put("committedLag",offsets.lag());n.set("es",es.json());
        return n;
    }
    static Thread thread(Runnable r){Thread t=new Thread(r);t.setDaemon(true);t.start();return t;}
    static void run(String file)throws Exception {new InventoryBench(KafkaBench.J.readTree(Path.of(file).toFile())).execute();}
    void execute()throws Exception {
        Files.createDirectories(out);Thread reader=thread(this::consume),observer=thread(es);
        if(!ready.await(30,TimeUnit.SECONDS)||consumerError!=null)throw new IOException("Kafka observer not ready: "+consumerError);
        try(AdminClient a=AdminClient.create(KafkaBench.auth(false));PrintWriter timeline=new PrintWriter(Files.newBufferedWriter(out.resolve("timeline.jsonl")))){
            if(KafkaBench.lag(a,TOPIC)!=0)throw new IOException("Search must drain before the next Inventory run");
            // Open a keep-alive HTTP connection before the first scheduled business action.
            KafkaBench.http("GET","http://inventory:8080/actuator/health/readiness",null);
            begin=System.nanoTime()+NS;end=begin+(warmup+seconds)*NS;es.steadyEnd=end;
            long wall=System.currentTimeMillis()+1000;steadyFromWall=wall+warmup*1000L;steadyToWall=steadyFromWall+seconds*1000L;
            AtomicBoolean connectorFailed=new AtomicBoolean();AtomicLong samples=new AtomicLong();
            ScheduledExecutorService monitor=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r);t.setDaemon(true);return t;});
            monitor.scheduleAtFixedRate(()->{try{
                ObjectNode n=point(a);
                if(samples.getAndIncrement()%5==0){JsonNode status=KafkaBench.http("GET",CONNECT,null);boolean ok=status.path("connector").path("state").asText().equals("RUNNING")&&status.path("tasks").size()==1&&status.path("tasks").get(0).path("state").asText().equals("RUNNING");n.put("connectorRunning",ok);if(!ok)connectorFailed.set(true);}
                timeline.println(KafkaBench.J.writeValueAsString(n));timeline.flush();
            }catch(Exception e){timeline.println("{\"monitorError\":\""+e.getClass().getSimpleName()+"\"}");timeline.flush();}},0,1,TimeUnit.SECONDS);
            for(int s=0;s<total;s++){
                long due=begin+(long)(s*(1e9/rate)),now;
                while((now=System.nanoTime())<due)LockSupport.parkNanos(Math.min(due-now,1_000_000L));
                if(now>=end||connectorFailed.get()||consumerError!=null){missed.addAndGet(total-s);steadyMissed.addAndGet(total-Math.max(s,warm));break;}
                if(now-due>100_000_000L){skip(s);continue;}
                send(s,due);
            }
            while(System.nanoTime()<end&&!connectorFailed.get()&&consumerError==null)LockSupport.parkNanos(1_000_000L);
            long stopped=System.nanoTime(),deadline=stopped+120*NS;boolean drained=false;
            while(System.nanoTime()<deadline&&consumerError==null){
                if(pending.get()==0&&seen.get()==accepted.get()&&es.outstanding()==0&&KafkaBench.lag(a,TOPIC)==0){drained=true;break;}
                Thread.sleep(200);
            }
            long drainMs=(System.nanoTime()-stopped)/1_000_000;stop=true;es.stop=true;reader.join(5000);observer.join(5000);monitor.shutdownNow();monitor.awaitTermination(5000,TimeUnit.MILLISECONDS);
            timeline.println(KafkaBench.J.writeValueAsString(point(a)));
            KafkaBench.save(out.resolve("stage-samples.json"),stageSamples);
            KafkaBench.save(out.resolve("projection-samples.json"),projectionObservedAt);
            ObjectNode r=KafkaBench.J.createObjectNode();r.put("name",run);r.put("rate",rate);r.put("seconds",seconds);r.put("warmup",warmup);r.put("planned",total);r.put("attempted",attempted.get());r.put("accepted",accepted.get());r.put("missed",missed.get());r.put("steadyMissed",steadyMissed.get());r.put("errors",errors.get());r.put("firstError",firstError);r.set("httpStatusCounts",KafkaBench.J.valueToTree(statuses));
            r.put("steadyStartedAt",Instant.ofEpochMilli(steadyFromWall).toString());r.put("steadyEndedAt",Instant.ofEpochMilli(steadyToWall).toString());r.put("steadyActionEps",steadyAccepted.get()/(double)seconds);
            r.put("physicalKafkaRecords",physical.get());r.put("uniqueKafkaEvents",seen.get());r.put("steadyKafkaEps",steadyPhysical.get()/(double)seconds);r.put("steadyUniqueKafkaEps",steadyUnique.get()/(double)seconds);r.put("kafkaRateClock","observer-read");r.put("kafkaPayloadBytes",kafkaBytes.get());r.put("startOffset",fromOffset);r.put("endOffset",untilOffset);r.put("invalidKafkaRecords",invalid.get());r.put("duplicateKafkaRecords",duplicates.get());r.put("consumerError",consumerError);r.put("connectorFailed",connectorFailed.get());r.put("drained",drained);r.put("drainMs",drainMs);
            r.set("schedulerLatenessMs",late.json());r.set("httpResponseMs",requestLatency.json());r.set("actionToKafkaReadMs",apiToKafka.json());r.set("eventTimeToKafkaRecordTimeMs",eventToKafka.json());r.set("es",es.json());
            boolean[] expectedStock=new boolean[skuCount];for(int i=0;i<skuCount;i++)expectedStock[i]=stockBySku.get(i)==1;
            KafkaBench.save(out.resolve("stock-after-accepted-actions.json"),expectedStock);
            KafkaBench.save(out.resolve("summary.json"),r);System.out.println(KafkaBench.J.writeValueAsString(r));
        }
    }
}
