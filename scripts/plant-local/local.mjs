// Local Windows development only. No credentials or client projects in the checkout.
import { spawn, spawnSync } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:net';
import { join, resolve } from 'node:path';
import { setTimeout as wait } from 'node:timers/promises';
import { smoke } from './smoke.mjs';

const action = process.argv[2];
const root = resolve(import.meta.dirname,'../..');
const web = resolve(root,'../factory-digital-twin-platform/apps/web');
const spp = join(root,'scripts/spp');
const api = 'http://127.0.0.1:28080', origin = 'http://127.0.0.1:25173';
const storage = 'http://127.0.0.1:28333';
const state = join(process.env.LOCALAPPDATA,'FactoryTwin','plant-local-v1');
const keys = join(state,'secrets.json'), account = join(state,'admin.json');
const children = new Set();
let closing = false;
const secret = () => randomBytes(32).toString('hex');

function compose(env,...args) {
  const result = spawnSync('docker.exe',['compose','-p','factory-plant-local-v1','-f','compose.yml',...args],
    {cwd:import.meta.dirname,env:{...process.env,...env},stdio:'inherit'});
  if (result.status !== 0) throw result.error ?? new Error('Docker Compose failed');
}
function launch(name,exe,args,cwd,env) {
  const child = spawn(exe,args,{cwd,stdio:'inherit',env:{...process.env,...env}});
  children.add(child);
  child.on('error',e => console.error(name,e.message));
  child.once('close',code => {
    children.delete(child);
    if (!closing) {
      console.error(name+' exited ('+code+')');
      stop(1);
    }
  });
}
function stop(code) {
  if (closing) return;
  closing = true;
  process.exitCode = code;
  for (const child of children) child.kill();
}
async function free(port) {
  const server = createServer();
  await new Promise((ok,fail) => {
    server.once('error',fail);
    server.listen(port,'127.0.0.1',()=>server.close(ok));
  });
}
async function ready(url) {
  for (let i=0;i<90 && !closing;i++) {
    try {
      const r=await fetch(url,{redirect:'error',signal:AbortSignal.timeout(2000)});
      await r.body?.cancel();
      if (r.ok) return;
    } catch {}
    await wait(1000);
  }
  throw new Error('Service unavailable: '+url);
}
async function bootstrap(token) {
  const path = api+'/api/v1/auth/bootstrap';
  const status = await fetch(path+'-status',{redirect:'error'});
  if (!status.ok) throw new Error('Bootstrap status HTTP '+status.status);
  if (!(await status.json()).setupRequired) return;
  if (!existsSync(account)) writeFileSync(account,JSON.stringify({
    identifier:'admin',email:'admin@local.test',displayName:'Plant Admin',password:secret()
  },null,2),{flag:'wx',mode:0o600});
  const response = await fetch(path,{method:'POST',redirect:'error',
    headers:{Origin:origin,'Content-Type':'application/json','X-Bootstrap-Token':token},
    body:readFileSync(account)});
  if (!response.ok) throw new Error('Bootstrap HTTP '+response.status);
}
async function run() {
  if (!['start','verify','down'].includes(action)) throw new Error('Usage: node scripts/plant-local/local.mjs start|verify|down');
  if (action==='down') {
    if (!existsSync(keys)) throw new Error('No local configuration');
    await free(28080);
    return compose(JSON.parse(readFileSync(keys)),'stop');
  }
  if (Number.parseInt(process.versions.node)<24) throw new Error('Node 24 required');
  const java=join(process.env.JAVA_HOME ?? '', 'bin/java.exe');
  const jar=join(root,'target/backend-0.1.0.jar');
  const vite=join(web,'node_modules/vite/bin/vite.js');
  for(const file of [java,jar,vite,join(web,'public/samples/Bottling-V2.spp')])
    if (!existsSync(file)) throw new Error('Run setup.ps1 first. Missing '+file);
  await free(28080);
  await free(25173);
  mkdirSync(state,{recursive:true});
  if (!existsSync(keys)) writeFileSync(keys,JSON.stringify({
    DATABASE_PASSWORD:secret(),VALKEY_PASSWORD:secret(),S3_ACCESS_KEY:secret(),S3_SECRET_KEY:secret(),
    BOOTSTRAP_TOKEN:secret(),TWIN_PLANT_WORKER_TOKEN:secret()
  }),{flag:'wx',mode:0o600});
  const credentials=JSON.parse(readFileSync(keys));
  const nodeEnv={TWIN_PLANT_WORKER_TOKEN:credentials.TWIN_PLANT_WORKER_TOKEN,
    TWIN_PLANT_API:api,TWIN_PLANT_ORIGIN:origin,TWIN_PLANT_NODE:process.execPath};
  const check=spawnSync('powershell.exe',['-NoProfile','-ExecutionPolicy','RemoteSigned','-File','start.ps1','-Check'],
    {cwd:spp,env:{...process.env,...nodeEnv},stdio:'inherit'});
  if(check.status!==0) throw new Error('Plant preflight failed');
  compose(credentials,'up','-d','--wait','--wait-timeout','120');
  launch('Java',java,['-jar',jar],root,{
    ...credentials,TWIN_MODE:'api',SERVER_ADDRESS:'127.0.0.1',PORT:'28080',SECURE_COOKIE:'false',
    DATABASE_URL:'jdbc:postgresql://127.0.0.1:25432/factory_twin',DATABASE_USER:'twin',
    VALKEY_HOST:'127.0.0.1',VALKEY_PORT:'26379',S3_ENDPOINT:storage,S3_PUBLIC_ENDPOINT:storage,
    S3_BUCKET:'factory-twin',DEFAULT_TENANT:'local',ALLOWED_ORIGINS:origin+','+api
  });
  await ready(api+'/health');
  await bootstrap(credentials.BOOTSTRAP_TOKEN);
  if(closing) return;
  launch('Vite',process.execPath,[vite,'--host','127.0.0.1','--port','25173','--strictPort'],web,{
    VITE_DEV_API_TARGET:api,VITE_API_BASE_URL:'',TWIN_DEV_STORAGE_BUCKET:'',TWIN_DEV_STORAGE_PORT:''
  });
  await ready(origin+'/api/v1/auth/bootstrap-status');
  if(closing) return;
  // Only this launcher owns the isolated API port. The ordinary worker uses start.ps1.
  launch('Plant',process.execPath,['worker.mjs'],spp,nodeEnv);
  console.log('Open '+origin+'/#/plant-lines | initial login file: '+account);
  if(action==='verify') {
    await smoke(origin,account);
    stop(0);
  } else console.log('Keep this terminal open. Stop after tasks finish with Ctrl+C.');
}
process.once('SIGINT',()=>stop(0));
process.once('SIGTERM',()=>stop(0));
run().catch(e=>{ console.error(e.message); stop(1); });
