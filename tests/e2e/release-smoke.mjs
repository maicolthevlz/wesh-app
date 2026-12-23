import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {readFile,mkdir} from 'node:fs/promises';
import {resolve,sep} from 'node:path';
import {chromium} from 'playwright';
const root=resolve('dist'), types={html:'text/html',js:'text/javascript',mjs:'text/javascript',css:'text/css',json:'application/json',woff2:'font/woff2'};
const server=createServer(async(req,res)=>{try{const p=resolve(root,'.'+(req.url==='/'?'/index.html':new URL(req.url,'http://localhost').pathname));if(!p.startsWith(root+sep))throw Error();res.writeHead(200,{'Content-Type':types[p.split('.').at(-1)]||'application/octet-stream'}).end(await readFile(p));}catch{res.writeHead(404).end();}});
await new Promise(r=>server.listen(0,'127.0.0.1',r));
const browser=await chromium.launch({executablePath:process.env.WESH_CHROMIUM_PATH,args:['--no-sandbox']});
try{
 const page=await browser.newPage({viewport:{width:390,height:844},deviceScaleFactor:1,reducedMotion:'reduce'}),errors=[];
 page.on('pageerror',e=>errors.push(e.message));
 const origin='http://127.0.0.1:'+server.address().port;
 await page.route('**/*',r=>new URL(r.request().url()).origin===origin?r.continue():r.abort());
 await page.addInitScript(()=>{window.Capacitor={getPlatform:()=> 'android',Plugins:{
 WeshProfile:{getProfile:async()=>({alias:'Sin alias',fingerprint:'0'.repeat(64)})},
 WeshChat:{addListener:async()=>{},getState:async()=>({status:'idle'}),listContacts:async()=>({contacts:[]})},
 WeshAccount:{status:async()=>({configured:true,signedIn:false})},
 WeshAds:{addListener:async()=>{},hide:async()=>{},setContext:async()=>{},getStatus:async()=>({allowed:false,configured:false,online:false,consent:{granted:false}})}
 }}});
 const start=performance.now();await page.goto(origin);await page.locator('#scan-summary').waitFor();const elapsed=performance.now()-start;
 assert.equal(await page.locator('#peers .row').count(),0);
 assert.equal(await page.locator('#beacons .radar-beacon').count(),0);
 const out=process.env.WESH_SCREENSHOTS||'/tmp/wesh-rc-captures';await mkdir(out,{recursive:true});
 await page.screenshot({path:out+'/01-radar-web-qa.png'});
 await page.getByRole('button',{name:'Chats',exact:true}).click();
 assert.equal(await page.getByText('HyperMesh y radio LoRa · laboratorio').count(),0);
 assert.equal(await page.getByRole('button',{name:'Activar conexión continua'}).count(),0);
 await page.screenshot({path:out+'/02-chat-web-qa.png'});
 await page.getByRole('button',{name:'Tú',exact:true}).click();
 await page.getByRole('button',{name:'Iniciar sesión o registrarse'}).click();
 await page.getByText('El registro público está pendiente',{exact:false}).waitFor();
 assert.equal(await page.getByRole('button',{name:'Crear cuenta'}).count(),0);
 await page.getByRole('button',{name:'Continuar sin cuenta'}).click();
 await page.getByRole('button',{name:'Ajustes',exact:false}).first().click();
 await page.getByRole('button',{name:'Privacidad y seguridad',exact:false}).click();
 await page.screenshot({path:out+'/03-privacidad-web-qa.png'});
 assert.deepEqual(errors,[]);
 console.log(JSON.stringify({status:'PASS',test:'consumer gates, no mock peers, no ads, no runtime errors',browserFirstRenderMs:Math.round(elapsed),note:'Headless Chromium on host, native bridges simulated; not Android performance.'}));
}finally{await browser.close();server.close();}
