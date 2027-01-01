const fs=require('fs'),assert=require('node:assert/strict'),vm=require('vm');
const db=new Map();global.localStorage={getItem:k=>db.get(k),setItem:(k,v)=>db.set(k,v)};global.window={};
const code=fs.readFileSync('app/music.js','utf8');
const client=()=>new Function(code+';return DCT')();
for(const m of fs.readFileSync('app/index.html','utf8').matchAll(/<script>([\s\S]+?)<\/script>/g))new vm.Script(m[1]);
const src='https://fixture.invalid/profile/manifest.json?opt=1',audio='https://cdn.invalid/a.flac';
let calls=[],drm=false;
global.fetch=async(url,opt)=>{
 calls.push(url);let path=new URL(url).pathname;
 if(url.startsWith('https://music.youtube.com/')){
 if(path==='/')return new Response('"INNERTUBE_API_KEY":"fixture","INNERTUBE_CLIENT_VERSION":"v"');
 let page=JSON.parse(opt.body).continuation;
 return Response.json({musicTwoRowItemRenderer:{subtitle:{simpleText:'Creator'},title:{simpleText:page?'Second':'First'},navigationEndpoint:{watchEndpoint:{videoId:page?'b':'a'}}},continuationCommand:page?null:{token:'page2'}})
 }
 if(url===src)return Response.json({name:'Mock'});
 if(path==='/profile/search')return Response.json({results:[{trackId:'123',name:'First',artist:'Creator'}]});
 if(path==='/profile/stream/123')return Response.json({streams:[{url:audio,drm}]});
 if(url===audio)return new Response(fs.readFileSync('/tmp/test.flac'));
 throw Error('Unknown URL')
};
(async()=>{
 let a=client();await a.install(src);a=client();assert.equal(a.addons.length,1);
 await assert.rejects(a.install('http://fixture.invalid'));
 const rows=(await a.api('search3',{query:'First'})).searchResult3.song;
 assert.equal(rows.length,2);assert.equal(await a.resolve(rows[0]),audio);
 const before=calls.length;a.preload(rows[0]);assert.equal(await a.resolve(rows[0]),audio);assert.equal(calls.length,before+1);
 assert(calls.some(x=>x.includes('/profile/stream/123?opt=1&quality=hi_res')));
 assert.equal(await a.verify(audio),'FLAC · 16 bit · 44.1 kHz');
 drm=true;await assert.rejects(a.resolve(rows[1]));
 assert.equal(a.match(rows[1],{...rows[1],title:'First remix'}),0);
 await a.install('https://music.youtube.com/playlist?list=PLfixture');
 const list=(await client().api('getPlaylist',{id:'b:VLPLfixture'})).playlist.entry;
 assert.deepEqual(list.map(x=>x.title),['First','Second']);
 console.log('PASS fixture add-on, persistence, matching, stream URL, DRM rejection, FLAC metadata, two-page playlist');
 const methods={};
 vm.runInNewContext(fs.readFileSync('svc/main.js','utf8').replace("server.listen(0,lan.address","server.listen(0,'127.0.0.1'"),{require:n=>n==='webos-service'?class{register(k,f){methods[k]=f}}:n==='os'?{networkInterfaces:()=>({a:[{address:'192.168.1.15'}]})}:require(n),Buffer,setTimeout:(f,t)=>setTimeout(f,t).unref()});
 const run=(k,payload={})=>new Promise(resolve=>methods[k]({payload,respond:r=>resolve(r.data)}));
 const p=await run('pair'),u=new URL(p.url);
 const qr=require('./app/qrcode.js')(0,'M');qr.addData(p.url);qr.make();assert(qr.createImgTag().includes('data:image'));

 function phone(method,origin,nonce){
  return new Promise((ok,no)=>{
   const headers={Host:u.host,'Content-Type':'application/x-www-form-urlencoded'};
   if(origin)headers.Origin=origin;
   const r=require('http').request({host:'127.0.0.1',port:u.port,path:u.pathname,method,headers},res=>{
    let body='';res.on('data',c=>body+=c);res.on('end',()=>ok({body,status:res.statusCode}))
   });r.on('error',no);r.end(method==='GET'?undefined:new URLSearchParams({nonce,link:src}).toString())
  })
 }
 const page=await phone('GET'),nonce=page.body.match(/name="nonce" value="([a-f0-9]+)"/)[1];
 assert.equal((await phone('POST','https://foreign.invalid',nonce)).status,403);
 for(const origin of ['null',undefined,u.origin])assert.equal((await phone('POST',origin,'bad')).status,403);
 assert.equal(await run('poll',p),'');
 assert.match((await phone('POST','null',nonce)).body,/Sent/);
 assert.match((await phone('POST',u.origin,nonce)).body,/expired/);
 assert.equal(await run('poll',{key:'incorrect'}),null);assert.equal(await run('poll',p),src);assert.equal(await run('poll',p),null);
 console.log('PASS QR creation and one-use pairing via loopback with simulated TV network and service host')
})().catch(e=>{console.error(e);process.exit(1)})
