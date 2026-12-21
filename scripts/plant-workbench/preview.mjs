// Local rehearsal only. No COM, video capture, business API or persistent data.
import { createServer } from "node:http";
import { randomBytes } from "node:crypto";
import { isDeepStrictEqual } from "node:util";

const origins = new Set(["http://127.0.0.1:5173", "http://localhost:5173"]);
const speeds = [1,3,10,30,120,600];
const extraKeys = { apply:["settings"], seek:["target"], speed:["speed"], start:[], pause:[], resume:[], stop:[], reset:[], finish:[] };
const shape = (value, keys) => value !== null && typeof value === "object" && !Array.isArray(value)
  && Object.keys(value).length === keys.length && keys.every(key => Object.hasOwn(value,key));
const integer = (n,min,max) => Number.isSafeInteger(n) && n>=min && n<=max;
const newId = () => randomBytes(6).toString("hex").toUpperCase();
const validId = id => typeof id === "string" && /^[A-F0-9]{12}$/.test(id);
const validRequest = id => typeof id === "string" && /^[a-zA-Z0-9_-]{12,64}$/.test(id);
class RequestError extends Error {
  constructor(status,code) { super(code); this.status=status; }
}
function requireInput(condition,code="BAD_REQUEST",status=400) {
  if (!condition) throw new RequestError(status,code);
}

function validateCommand(body, limits, shift) {
  const action=body?.action;
  requireInput(typeof action==="string" && Object.hasOwn(extraKeys,action));
  requireInput(shape(body,["requestId","revision","runId","action",...extraKeys[action]]) &&
    validRequest(body.requestId) && validId(body.runId) && Number.isSafeInteger(body.revision) && body.revision>=0);
  if (action==="apply") {
    requireInput(shape(body.settings,Object.keys(limits)) &&
      Object.entries(limits).every(([k,range])=>integer(body.settings[k],...range)),"BAD_RECIPE");
  }
  if (action==="seek") requireInput(integer(body.target,0,shift),"BAD_TARGET");
  if (action==="speed") requireInput(speeds.includes(body.speed),"BAD_SPEED");
}

// Rows before the acknowledged output count never change. Replace all WIP
// on each read, including an empty finish column while a process is running.
function eventRows(stations,run,base,loaded,t) {
  const rows=[];
  for (let i=base;i<loaded;i++) {
    for (const [index,{id}] of stations.entries()) {
      const enter=run.start[id][i], finish=run.finish[id][i];
      if (enter>t) break;
      const next=stations[index+1];
      const released=next?run.start[next.id][i]:finish;
      rows.push([i+1,id,enter,finish<=t?finish:"",released<=t?released:""].join(","));
    }
  }
  return rows;
}

function sessionFor({simulate,baseline,limits,atTime,stations,SHIFT},now) {
  const session=newId(), receipts=new Map();
  const empty=Object.fromEntries(stations.map(({id})=>[id,[]]));
  function hourly(t) {
    return Array.from({length:Math.floor(t/3600)},(_,i)=>atTime(run,(i+1)*3600).out);
  }
  let run=simulate(baseline), runId=newId(), revision=1, seq=0;
  let speed=1, state="ready", anchor=now(), seconds=0;
  function tick() {
    const time=now();
    if (state==="running") {
      seconds=Math.min(SHIFT,seconds+Math.max(0,time-anchor)*speed/1000);
      if (seconds===SHIFT) { state="completed"; revision++; }
    }
    anchor=time;
    return Math.floor(seconds*1000)/1000;
  }
  function snapshot(input) {
    requireInput(shape(input,["runId","after"]) && (input.runId==="" || validId(input.runId)) &&
      integer(input.after,0,Number.MAX_SAFE_INTEGER));
    const simTime=tick();
    // The COM worker confirms an empty line after reset, before the first load event.
    const frame=atTime(state==="ready"?{...run,start:empty,finish:empty}:run,simTime);
    const base=input.runId===runId?input.after:0;
    requireInput(base<=frame.out,"CURSOR");
    const {loaded,out,inLine,count:nativeWip,state:states}=frame;
    return {source:"local-preview",version:"SMT Local",session,pid:process.pid,runId,revision,seq:++seq,
      simTime,capturedAt:now(),state,speed,settings:run.settings,loaded,out,inLine,states,nativeWip,
      motionBufferMs:175,base,rows:eventRows(stations,run,base,loaded,simTime),
      aoiPaused:states.aoi==="stopped",hourly:hourly(simTime),results:[],canSeek:true};
  }

  function execute({action,settings,target,speed:nextSpeed}) {
    const active=state==="running" || state==="paused";
    const terminal=state==="completed" || state==="stopped";
    const allowed={start:state==="ready",pause:state==="running",resume:state==="paused",stop:active,
      reset:true,apply:true,seek:true,speed:!terminal,finish:!terminal};
    requireInput(allowed[action],"NOT_ALLOWED",409);
    if (action==="apply" || action==="reset" || (action==="seek" && (target<seconds || state==="stopped" || (target===0 && state!=="ready")))) {
      if (action==="apply") run=simulate(settings);
      runId=newId();
      seconds=0;
    }
    if (action==="speed") speed=nextSpeed;
    else if (action==="seek") {
      seconds=target;
      state=target===0?"ready":target===SHIFT?"completed":"paused";
    } else if (action==="finish") { seconds=SHIFT; state="completed"; }
    else state={start:"running",resume:"running",apply:"running",stop:"stopped",pause:"paused",reset:"ready"}[action];
    revision++;
  }
  function command(body) {
    validateCommand(body,limits,SHIFT);
    const previous=receipts.get(body.requestId);
    if (previous) {
      requireInput(isDeepStrictEqual(previous.body,body),"STALE",409);
      return previous.ack;
    }
    tick();
    requireInput(body.runId===runId && body.revision===revision,"STALE",409);
    execute(body);
    const ack={requestId:body.requestId,action:body.action,runId,revision,seq:++seq,
      simTime:Math.floor(seconds*1000)/1000,state,settings:run.settings};
    receipts.set(body.requestId,{body,ack});
    if (receipts.size>96) receipts.delete(receipts.keys().next().value);
    return ack;
  }
  return {
    "/v1/snapshot":snapshot, "/v1/command":command,
    "/v1/receipt":input=>{
      requireInput(shape(input,["requestId"]) && validRequest(input.requestId));
      requireInput(receipts.has(input.requestId),"UNKNOWN_RECEIPT",404);
      return receipts.get(input.requestId).ack;
    }
  };
}

async function readJSON(req) {
  const chunks=[];
  let size=0;
  for await (const chunk of req) {
    size+=chunk.length;
    requireInput(size<=2048,"TOO_LARGE",413);
    chunks.push(chunk);
  }
  try { return JSON.parse(Buffer.concat(chunks).toString("utf8")); }
  catch (e) {
    if (e instanceof SyntaxError) throw new RequestError(400,"BAD_JSON");
    throw e;
  }
}

export function createPreviewServer(engine,now=Date.now) {
  const routes=sessionFor(engine,now);
  return createServer({requestTimeout:5000,headersTimeout:5000},async(req,res)=>{
    res.setHeader("Content-Type","application/json");
    res.setHeader("Cache-Control","no-store");
    try {
      const origin=req.headers.origin;
      requireInput(req.headers.host==="127.0.0.1:"+req.socket.localPort && origins.has(origin),"LOCAL_ONLY",403);
      res.setHeader("Access-Control-Allow-Origin",origin);
      res.setHeader("Vary","Origin");
      requireInput(Object.hasOwn(routes,req.url),"NOT_FOUND",404);
      if (req.method==="OPTIONS") {
        res.setHeader("Access-Control-Allow-Methods","POST");
        res.setHeader("Access-Control-Allow-Headers","Content-Type, X-SMT-Client");
        res.writeHead(204).end();
        return;
      }
      requireInput(req.method==="POST","METHOD",405);
      requireInput(req.headers["x-smt-client"]==="plant-demo-v1","LOCAL_ONLY",403);
      requireInput(req.headers["content-type"]==="application/json","BAD_TYPE",415);
      const input=await readJSON(req);
      res.end(JSON.stringify(routes[req.url](input)));
    } catch (e) {
      if (!(e instanceof RequestError)) console.error("SMT rehearsal request failed",req.url,e);
      res.statusCode=e instanceof RequestError?e.status:500;
      res.end(JSON.stringify({error:e instanceof RequestError?e.message:"PREVIEW_ERROR"}));
    }
  });
}
