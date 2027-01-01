const fs=require('fs'),vm=require('vm'),assert=require('node:assert/strict');
const source=fs.readFileSync('app/index.html','utf8'),methods={};
vm.runInNewContext(fs.readFileSync('svc/main.js','utf8').replace("server.listen(0,lan.address","server.listen(0,'127.0.0.1'"),{__dirname:__dirname+'/svc',require:n=>n==='webos-service'?class{register(k,f){methods[k]=f}}:n==='os'?{networkInterfaces:()=>({a:[{address:'192.168.1.15'}]})}:require(n),Buffer,setTimeout:(f,t)=>setTimeout(f,t).unref()});
const run=(k,payload={})=>new Promise(resolve=>methods[k]({payload,respond:r=>resolve(r.data)}));
(async()=>{
 const p=await run('pair',{remote:true}),u=new URL(p.url);
 function req(fields,origin=u.origin){
  return new Promise((ok,no)=>{
   const r=require('http').request({host:'127.0.0.1',port:u.port,path:u.pathname,method:fields?'POST':'GET',headers:{Host:u.host,Origin:origin}},res=>{
    let body='';res.on('data',c=>body+=c).on('end',()=>ok({body,status:res.statusCode}))
   });r.on('error',no);r.end(fields?new URLSearchParams(fields).toString():undefined)
  })
 }
 const page=(await req()).body;
 new vm.Script(page.match(/<script [^>]+>([\s\S]+?)<\/script>/)[1]);
 const nonce=page.match(/nonce="(\w+)"/)[1],fields={nonce,cmd:'search',arg:'Artist'};
 assert.equal((await req(fields,'https://foreign.invalid')).status,403);
 assert.equal((await req({...fields,nonce:'bad'})).status,403);
 assert.equal((await req({...fields,cmd:'install'})).status,400);
 await run('poll',{key:p.key,state:{title:'Playing'}});
 assert.equal(JSON.parse((await req(fields)).body).title,'Playing');
 assert.equal((await run('poll',p)).commands[0].arg,'Artist');
 assert.equal((await run('poll',p)).commands.length,0);
 await run('close',p);
 let saved,events={},P={queue:[{id:'private:1',title:'Private'},{id:'2',title:'A',direct:'https://secret.invalid',duration:200},{id:'3',title:'B'}],i:1};
 const el={addEventListener:(k,f)=>events[k]=f},audio={...el,currentTime:85};
 const c={listenAudio:el.addEventListener,P,cur:()=>P.queue[P.i],store:{set:(k,v)=>saved=v,get:()=>saved},audio,window:el,document:el,DCT:{remember:t=>t},dctLoading:false,dctFailed:false,dctSeq:3,$:()=>({}),fmt:String,dur:()=>200};
 vm.createContext(c);vm.runInContext(source.slice(source.indexOf('let resumeSong='),source.indexOf('function stopPair()')),c);
 c.saveSession();assert(!/secret|Private/.test(JSON.stringify(saved)));P.queue=[];c.restoreSession();assert.equal(P.queue.length,2);assert.equal(c.cur().title,'A');
 audio.currentTime=0;vm.runInContext('resumeTicket=3',c);events.loadedmetadata();assert.equal(audio.currentTime,85);
 console.log('PASS remote, origin checks, command delivery, resume and private track exclusion')
})().catch(e=>{console.error(e);process.exit(1)})
