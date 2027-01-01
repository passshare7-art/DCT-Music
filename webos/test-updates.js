const fs=require('fs'),vm=require('vm'),assert=require('node:assert/strict');
const latest=require('./latest.json'),future={...latest,version:'1.0.0',url:'https://other.invalid'};
let buttons,call,later=0,notice;
const el={classList:{add(){}},setAttribute(){},hidden:true,lastChild:{focus(){}},appendChild(){}};
const ctx={document:{createElement:()=>({})},window:{PalmServiceBridge:class{
 call(path,p){call={path,...JSON.parse(p)};this.onservicecallback('{"finished":true,"returnValue":true}')}
 cancel(){}
}},audio:{paused:true},store:{get:()=>later,set:(k,v)=>later=v},DCT:{call:async()=>JSON.stringify(future)},$:()=>el,menu:(name,items)=>buttons=items,toast:t=>notice=t,saveSession(){},setTimeout,clearTimeout};
const u=vm.runInNewContext(fs.readFileSync('app/updates.js','utf8')+';Updates',ctx);
assert.equal(u.current,latest.version);assert.equal(u.parse(JSON.stringify(latest)),null);
assert(u.newer('0.1.14','0.1.9'));assert(!u.newer('0.1.9','0.1.14'));
for(const bad of [{id:'other'},{sha256:'invalid'},{version:'../1'}])assert.throws(()=>u.parse(JSON.stringify({...future,...bad})));
(async()=>{
 await u.check();assert(!call);buttons[1][1]();buttons=null;
 await u.check();assert(!buttons);await u.check(true);assert(!call);
 buttons[0][1]();assert(call.path.endsWith('hbchannel.service/install'));assert.equal(call.ipkHash,latest.sha256);assert(call.ipkUrl.endsWith('webos/DCT-Music-webOS-1.0.0.ipk'));assert.match(notice,/installed/);
 ctx.window={};ctx.document={createElement:()=>({})};ctx.qrcode=require('./app/qrcode.js');buttons[0][1]();assert.match(el.textContent,/scan/);
 console.log('PASS versions, validation, defer, manual override, consent, simulated install, QR fallback')
})()
