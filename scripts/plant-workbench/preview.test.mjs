import { test } from "node:test";
import assert from "node:assert/strict";
import { once } from "node:events";
import { pathToFileURL } from "node:url";
import { resolve } from "node:path";
import { createPreviewServer } from "./preview.mjs";

const engine = await import(pathToFileURL(resolve(process.env.TWIN_PLATFORM_DIR, "apps/web/src/plant/line.ts")));
const origin = "http://127.0.0.1:5173";
async function fixture(t) {
  let now = Date.now();
  const server = createPreviewServer(engine, () => now);
  server.listen(0, "127.0.0.1");
  await once(server,"listening");
  t.after(() => server.close());
  const post = async (path, body, options={}) => {
    const res = await fetch("http://127.0.0.1:" + server.address().port + "/v1/" + path, {
      method:"POST", body: JSON.stringify(body),
      headers:{Origin:origin,"X-SMT-Client":"plant-demo-v1","Content-Type":"application/json", ...options},
    });
    return { status:res.status, data:await res.json() };
  };
  const snapshot = async (runId="",after=0) => {
    const reply=await post("snapshot",{runId,after});
    assert.equal(reply.status,200);
    return reply.data;
  };
  const command = (s,action,fields={}) => ({runId:s.runId,revision:s.revision,requestId:crypto.randomUUID(),action,...fields});
  const send = async (...args) => {
    const response=await post("command",command(...args));
    assert.equal(response.status,200,JSON.stringify(response.data));
    return response.data;
  };
  return {post,snapshot,command,send,advance:ms=>now+=ms};
}
test("HTTP preview has its own identity and keeps running without subscribers, with incremental rows",async t=>{
  const {snapshot,send,advance}=await fixture(t);
  const s=await snapshot();
  assert.equal(s.source,"local-preview");
  assert.equal(s.state,"ready");
  assert.deepEqual(s.rows,[]);
  assert.equal(s.inLine,0);
  const run=await send(s,"start");
  await send(run,"speed",{speed:30});
  advance(60000);
  const f=await snapshot();
  assert.equal(f.simTime,1800);
  assert.equal(f.out,54);
  assert.equal(f.rows.length>=54*8,true);
  assert.ok(f.rows.every(row=>/^\d+,[a-z]+,\d+,\d*,\d*$/.test(row)));
  assert.equal(f.rows[0],"1,loader,0,8,8");
  assert.equal(f.rows.filter(row=>row.endsWith(",")).length,f.inLine);
  const partial=await snapshot(f.runId,f.out);
  assert.equal(partial.base,54);
  assert.ok(partial.rows.length && partial.rows.every(row=>parseInt(row)>54));
  const paused=await send(f,"pause");
  advance(10000);
  assert.equal((await snapshot()).simTime,1800);
  await send(paused,"resume");
  advance(1000);
  assert.equal((await snapshot()).simTime,1830);
});
test("7 minute AOI interruption, buffer backpressure, restart and new batch on rewind",async t=>{
  const {snapshot,send}=await fixture(t);
  const s=await snapshot();
  const applied=await send(s,"apply",{settings:{...s.settings,stop:7}});
  assert.notEqual(applied.runId,s.runId);
  const at=async target=>{await send(await snapshot(),"seek",{target});return snapshot();};
  assert.equal((await at(1790)).states.aoi,"active");
  assert.equal((await at(1800)).states.aoi,"stopped");
  const jam=await at(1920);
  assert.equal(jam.nativeWip.buffer,5);
  assert.equal(jam.states.placer,"blocked");
  assert.equal((await at(2220)).states.aoi,"active");
  const rewound=await at(1790);
  assert.notEqual(rewound.runId,jam.runId);
  assert.equal((await snapshot(jam.runId,jam.out)).base,0);
  const end=await send(rewound,"finish");
  assert.equal(end.state,"completed");
  const done=await snapshot();
  assert.equal(done.out,945);
  assert.equal(done.hourly.length,8);
  assert.equal(done.hourly[7],done.out);
  assert.equal((await send(end,"reset")).state,"ready");
});
test("command retries return the same receipt, stale writes and out-of-range inputs fail",async t=>{
  const {post,snapshot,command}=await fixture(t);
  const s=await snapshot();
  const request=command(s,"apply",{settings:{...s.settings,stop:7}});
  const first=await post("command",request);
  assert.equal(first.status,200);
  assert.deepEqual(await post("command",request),first);
  assert.deepEqual(await post("receipt",{requestId:request.requestId}),first);
  assert.equal((await post("command",{...request,settings:s.settings})).status,409);
  assert.equal((await post("command",command(s,"start"))).status,409);
  const current=await snapshot();
  for(const [action,args] of [["seek",{target:-1}],["speed",{speed:9}],["apply",{settings:{...s.settings,stop:31}}],["apply",{settings:{...s.settings,stop:"7"}}],["pause",{other:"input"}],["unknown",{}]]) {
    assert.equal((await post("command",command(current,action,args))).status,400);
  }
  assert.equal((await snapshot()).revision,current.revision);
});
test("restrict origin, header, request size and snapshot cursor",async t=>{
  const {post,snapshot}=await fixture(t);
  const payload={runId:"",after:0};
  assert.equal((await post("snapshot",payload,{Origin:"http://example.org"})).status,403);
  assert.equal((await post("snapshot",payload,{"X-SMT-Client":"other"})).status,403);
  assert.equal((await post("snapshot",{...payload,runId:"x".repeat(2200)})).status,413);
  const s=await snapshot();
  assert.equal((await post("snapshot",{runId:s.runId,after:2})).status,400);
});
test("subsecond motion, stop, invalid transitions and reset never reuse a stopped batch", async t=>{
  const {snapshot,post,send,command,advance}=await fixture(t);
  const fresh=await snapshot();
  assert.match(fresh.session,/^[A-F0-9]{12}$/);
  const running=await send(fresh,"start");
  advance(250);
  assert.equal((await snapshot()).simTime,0.25);
  const stopped=await send(running,"stop");
  advance(15000);
  assert.equal((await snapshot()).simTime,0.25);
  assert.equal((await post("command",command(stopped,"resume"))).status,409);
  const reset=await send(stopped,"reset");
  assert.notEqual(reset.runId,stopped.runId);
  assert.equal(reset.state,"ready");
  assert.equal(reset.simTime,0);
});

// Optional shared contract check. Only import the pure validators, never the COM bridge.
if (process.env.SMT_SESSION_MODULE) test("Windows command and event validators accept preview batches",async t=>{
  const {prepare,Shift}=await import(pathToFileURL(resolve(process.env.SMT_SESSION_MODULE)));
  const {snapshot,command,send,advance}=await fixture(t);
  let current,shift,count=0;
  async function read(action="sample") {
    const previous=current;
    current=await snapshot(previous?.runId,previous?.out);
    const reset=previous?.runId!==current.runId;
    if (reset) shift=new Shift();
    const {rows,state,states,hourly,...fields}=current;
    const result=shift.accept({...fields,running:state==="running",changes:rows.join(";")},action,reset?undefined:previous);
    assert.equal(result.state,state);
    assert.deepEqual(result.states,states);
    assert.deepEqual(result.hourly,hourly);
    count++;
  }
  async function perform(action,fields={}) {
    prepare(command(current,action,fields),current);
    await send(current,action,fields);
    await read(action);
  }
  await read();
  const settingsList=[engine.baseline,{...engine.baseline,stop:7},
    {placer:12,aoi:14,stop:1,capacity:8},{placer:45,aoi:40,capacity:1,stop:30}];
  for (const settings of settingsList) {
    await perform("speed",{speed:1});
    await perform("apply",{settings});
    for (const ms of [500,8500,105000,802000,845000,128000,609000,2031000,6021000]) {
      advance(ms);
      await read();
    }
    await perform("pause");
    await perform("seek",{target:1790});
    await perform("seek",{target:1920});
    await perform("resume");
    await perform("speed",{speed:10});
    await perform("finish");
    await perform("reset");
  }
  assert.equal(count,73);
});
