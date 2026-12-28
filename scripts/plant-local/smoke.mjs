import {readFileSync} from 'node:fs';
import {createHash} from 'node:crypto';
import {setTimeout as wait} from 'node:timers/promises';

// Explicit opt-in. Creates a real sample project, never alters other projects.
export async function smoke(origin,account) {
  const headers = {Origin:origin};
  async function call(path,body) {
    const multipart = body instanceof FormData;
    const r=await fetch(origin+'/api/v1/'+path,{
      method:body?'POST':'GET',redirect:'error',signal:AbortSignal.timeout(60000),
      headers:body&&!multipart?{...headers,'Content-Type':'application/json'}:headers,
      body:body?(multipart?body:JSON.stringify(body)):undefined
    });
    if (!r.ok) throw new Error(path+' HTTP '+r.status);
    if (path==='auth/login') headers.Cookie=r.headers.getSetCookie().map(s=>s.split(';')[0]).join('; ');
    return r.json();
  }
  async function poll(path,key) {
    let last;
    for(let i=0;i<300;i++) {
      const item=(await call(path))[key];
      if(item.status!==last) console.log(key,item.status);
      last=item.status;
      if(last==='ready') return item;
      if(last==='failed') throw new Error(key+' failed: '+item.message);
      await wait(1000);
    }
    throw new Error(key+' timed out; check the worker, license and application logs');
  }
  const {identifier,password}=JSON.parse(readFileSync(account));
  await call('auth/login',{identifier,password});
  const r=await fetch(origin+'/samples/Bottling-V2.spp',{redirect:'error'});
  const bytes=await r.arrayBuffer();
  if (!r.ok || createHash('sha256').update(new Uint8Array(bytes)).digest('hex')!==
    '086df80104a97af868d96cea2bf623911614f9256505a6bce64e1d0a816ae961') throw new Error('Bottling-V2 integrity mismatch');
  const body=new FormData();
  body.append('name','水果灌装线 · 验收 '+Date.now());
  body.append('file',new Blob([bytes]),'Bottling-V2.spp');
  const {project}=await call('plant-projects',body);
  const path='plant-projects/'+project.id;
  const data=await poll(path,'project');
  const {run}=await call(path+'/runs',{version:data.version,frameId:'all',seconds:600,changes:[]});
  const result=await poll(path+'/runs/'+run.id,'run');
  const scopes=result.result.scopes;
  const total=scopes.flatMap(s=>s.outputs).reduce((n,o)=>n+o.count,0);
  const meters=scopes.flatMap(s=>s.dynamics?.channels??[]).filter(c=>c.kind==='display');
  const preview=data.frames.some(f=>f.hasModel);
  console.log({total,meters:meters.length,preview});
  if(total!==60 || meters.length!==3 || !scopes.every(s=>s.seconds===600)) throw new Error('Unexpected Plant result');
  console.log('PASS: Bottling-V2, 600 seconds, 60 bottles, 3 meters.');
}
