/** Mirror the public Checkout contract: query ambiguous outcomes; replay only confirmed absence. */
export async function recoverSubmission(initial,{read,replay,pause,expired,adaptivePoll=false}) {
  let current=initial;
  let attempts=0;
  while(!current.data?.order_id&&!expired()){
    const absent=current.status===404&&current.data?.code==='SUBMISSION_NOT_FOUND';
    if(!absent&&![0,202,429,503].includes(current.status))throw Error(`submit_${current.status}_${current.data?.code}`);
    const recovering=current.status!==202||current.data?.state==='RESULT_UNKNOWN';
    const backoff=adaptivePoll&&recovering&&!absent?Math.min(8,2**Math.min(++attempts,3)):0;
    await pause(backoff?Math.max(current.retryAfter??2,backoff):current.retryAfter);
    if(expired())break;
    current=absent?await replay():await read();
  }
  return current;
}
