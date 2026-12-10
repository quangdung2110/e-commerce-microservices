import concurrent.futures as cf, collections, importlib.util, json, random, time, uuid
from pathlib import Path
d=Path("docs/performance/arch-latency-concurrency-evidence-2026-12-10")
s=importlib.util.spec_from_file_location("base",d/"full_compose_bench.py")
b=importlib.util.module_from_spec(s); s.loader.exec_module(b)
g=b.KeepAliveClient(b.GATEWAY,8)
out=d/"higher-load-repeat.json"
rows=[]
rng=random.Random(20261210)
def run(name,rate,fn,seconds=30):
    import re, urllib.request
    def snapshot():
        vals={}
        for port in (8093,8096):
            try:
                with urllib.request.urlopen(f"http://127.0.0.1:{port}/actuator/prometheus",timeout=4) as resp:
                    for line in resp.read().decode().splitlines():
                        if re.match(r"(pdp_dependency_calls_seconds_count|checkout_dependency_calls_seconds_count|checkout_preview_admission_total|checkout_redis_failures_total)\{",line):
                            key,val=line.rsplit(" ",1)
                            vals[key]=float(val)
            except OSError:
                pass
        return vals
    before=snapshot()
    pending=set(); results=[]; lost=0
    with cf.ThreadPoolExecutor(max_workers=128) as pool:
        start=time.monotonic()+.1
        for i in range(rate*seconds):
            due=start+i/rate
            time.sleep(max(0,due-time.monotonic()))
            done={f for f in pending if f.done()}
            pending-=done
            results.extend(f.result() for f in done if f.result() is not None)
            if len(pending)>=128 or time.monotonic()-due>.1:
                if i>=rate*10: lost+=1
                continue
            pending.add(pool.submit(fn,i,i>=rate*10))
        results.extend(r for f in cf.as_completed(pending) if (r:=f.result()) is not None)
    sent=[r for r in results if r[0]!='busy']
    ok=[r[1] for r in sent if r[0]==200 and r[2] not in ('degraded','no_token')]
    counts=collections.Counter(str(r[0])+'/'+r[2] for r in results)
    row=dict(scenario=name,rate=rate,seconds=seconds-10,offered=rate*(seconds-10),sent=len(sent),generator_dropped=lost,buyers_busy=len(results)-len(sent),ok=len(ok),p95=round(b.pct(sorted(ok),.95),2) if ok else None,p99=round(b.pct(sorted(ok),.99),2) if ok else None,counts=counts)
    row["metric_delta"]={k:v-before.get(k,0) for k,v in snapshot().items() if v>before.get(k,0)}
    rows.append(row); out.write_text(json.dumps(rows,indent=2)); print(json.dumps(row),flush=True)
def pdp(slug,measure):
    st,ms,data,err=g.request("GET",f"/api/v1/storefront/products/bench-prod-{slug:04d}")
    code=(data.get("code") or "") if isinstance(data,dict) else ""
    if st==200 and isinstance(data,dict):
        for key in ("inventory_section","review_section"):
            section=data.get(key)
            if isinstance(section,dict) and section.get("status") not in (None,"AVAILABLE"):
                code="degraded"
    return (st,ms,code) if measure else None
for n in range(1,11): pdp(n,False)
for dist in ("uniform",):
    for rate in (10,25,50,25,100):
        slugs=[rng.randint(1,10 if dist=="hot" else 120) for _ in range(rate*30)]
        run("pdp_"+dist,rate,lambda i,m:pdp(slugs[i],m))
        time.sleep(12)
try:
    users=b.login_users(d/"bench-tokens.json")
    promo=b.psql("promotion_service","SELECT id FROM promotions WHERE code = 'BENCH-VOUCHER-1' LIMIT 1;")
    import queue
    free=queue.Queue()
    for u in users: free.put(u)
    def preview(i,measure):
        try: u=free.get_nowait()
        except queue.Empty: return ("busy",0,"") if measure else None
        try:
            body={"delivery_address_id":u["address_id"]}
            if i%2==0: body["promotion_id"]=promo
            st,ms,data,err=g.request("POST","/api/v1/checkout/preview",headers={"Authorization":"Bearer "+u["token"],"Idempotency-Key":str(uuid.uuid4())},body=body)
            code=(data.get("code") or "") if isinstance(data,dict) else ""
            if st==200 and not (isinstance(data,dict) and data.get("checkout_token")): code="no_token"
            return (st,ms,code) if measure else None
        finally: free.put(u)
    for rate in (2,10):
        run("checkout_preview",rate,preview)
        time.sleep(12)
except Exception as e:
    print("Checkout setup failed:",type(e).__name__,str(e)[:180],flush=True)
    raise
