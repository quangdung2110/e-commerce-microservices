import {distribution, summarize, evaluateSlo} from './stats.mjs';

// Aggregate deltas at equal timestamps: [start,end) intervals never overlap at replacement.
export function journeyOccupancy(rows, from, to, target) {
  const deltas = new Map([[from, 0], [to, 0]]);
  for (const r of rows) {
    const a = Math.max(from, r.startedAt), b = Math.min(to, r.paidAt ?? r.finishedAt);
    if (!(b > a)) continue;
    deltas.set(a, (deltas.get(a) ?? 0) + 1);
    deltas.set(b, (deltas.get(b) ?? 0) - 1);
  }
  let active = 0, last = from, area = 0, peak = 0, coverage = 0, exact = 0;
  const histogram = new Map(), timeline = [];
  for (const [at, delta] of [...deltas].sort((a,b)=>a[0]-b[0])) {
    const ms = at-last;
    histogram.set(active, (histogram.get(active) ?? 0)+ms);
    area += active*ms;
    if (active >= .95*target) coverage += ms;
    if (active >= target) exact += ms;
    active += delta; if (at < to) peak = Math.max(peak,active);
    timeline.push({at,active}); last=at;
  }
  const windowMs=to-from, quantile=q=>{
    let total=0; for(const [n,ms] of [...histogram].sort((a,b)=>a[0]-b[0])) {
      total+=ms; if(total>=windowMs*q)return n;
    } return 0;
  };
  return {target,windowStart:from,windowEnd:to,windowMs,peak,
    timeWeightedMean:windowMs?area/windowMs:0,
    fractionAt95PercentTarget:windowMs?coverage/windowMs:0,
    fractionAtTarget:windowMs?exact/windowMs:0,p5:quantile(.05),p50:quantile(.5),p95:quantile(.95),timeline};
}

export function journeySummary(rows, requests, {from,to,target,convergence=[]}) {
  const observed=new Map(convergence.map(r=>[r.actor,r]));
  const cohort=rows.filter(r=>r.startedAt>=from&&r.startedAt<to).map(r=>{
    const c=observed.get(r.actor);
    return {...r,convergedAt:c?.convergedAt};
  });
  const scopedRequests=requests.filter(r=>r.at>=from&&r.at<to);
  const s=summarize(cohort,scopedRequests);
  const errors=scopedRequests.filter(r=>r.status===0||r.status>=400||r.error);
  // Preview includes failed later journeys, not just successful payments.
  s.previewMs=distribution(cohort.filter(r=>r.previewAt).map(r=>r.previewAt-r.startedAt));
  s.readyMs=distribution(cohort.filter(r=>r.readyAt).map(r=>r.readyAt-r.submitAt));
  s.concurrency=journeyOccupancy(rows,from,to,target);
  s.completionsInWindow=rows.filter(r=>r.paidAt>=from&&r.paidAt<to).length;
  s.completionsPerSecond=s.completionsInWindow/((to-from)/1000);
  s.httpErrors=errors.length;
  s.http429=errors.filter(r=>r.status===429).length;
  // Strict gate covers all attempts belonging to the steady-start cohort, including drain.
  const actors=new Set(cohort.map(r=>r.actor));
  s.cohortRequestErrors=requests.filter(r=>actors.has(r.actor)&&(r.status===0||r.status>=400||r.error)).length;
  s.strictZeroErrors=cohort.length>0&&s.paid===s.sessions&&s.cohortRequestErrors===0;
  s.slo=evaluateSlo(s);
  s.slo.observedLatencyAndSuccessPass &&= s.concurrency.fractionAt95PercentTarget>=.95;
  s.allSessionDurationMs=distribution(cohort.map(r=>(r.paidAt??r.finishedAt)-r.startedAt));
  s.unobservedConvergence=cohort.filter(r=>r.paidAt&&!r.convergedAt).length;
  return s;
}
