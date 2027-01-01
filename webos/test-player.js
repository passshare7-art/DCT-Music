const fs=require('fs'),vm=require('vm'),assert=require('node:assert/strict');
global.localStorage={getItem:()=>null};global.window={};
const client=new Function(fs.readFileSync('app/music.js','utf8')+';return DCT')();
const url='https://is1-ssl.mzstatic.com/image/thumb/example/100x100bb.jpg';
assert.equal(client.artwork(url,800),url.replace('100x100','1200x1200'));
assert.equal(client.artwork(url+'?signed=1',800),url+'?signed=1');
assert.equal(client.artwork('https://example.org/100x100bb.jpg',800),'https://example.org/100x100bb.jpg');
let open=false,played=false;
const html=fs.readFileSync('app/index.html','utf8'),status={},track={title:'Test'},P={queue:[track],i:0};
const noop=()=>{};
const context={P,dctSeq:0,cur:()=>track,$:x=>x==='#np'?{classList:{contains:()=>open}}:status,setNP:v=>open=v,paintMeta:noop,markCurrent:noop,renderQueue:noop,toast:noop,audio:{pause:()=>played=false,play:()=>played=true},api:async()=>{},DCT:{resolve:async(t,cb)=>{cb({album:'Example',duration:200});return 'fixture'},verify:async()=>''}};
vm.runInNewContext(html.slice(html.indexOf('let playedSource='),html.indexOf('function next(auto)')),context);
(async()=>{await context.loadAt(0,true,true);assert(open&&played);assert.equal(track.album,'Example');assert.equal(track.duration,200);
 let checks=0;context.setTimeout=noop;context.DCT.verify=async()=>{checks++;return ""};await context.loadAt(0);assert.equal(checks,0);context.playbackStarted();context.playbackStarted();assert.equal(checks,1);assert.match(status.textContent,/Buffer/);
open=false;await context.loadAt(0);assert(!open);
context.DCT.resolve=async()=>{throw Error('Offline')};await context.loadAt(0,true,true);assert(!played);assert.match(status.textContent,/Play to retry/);
console.log('PASS artwork URL sizing, signed URLs, auto-open, metadata, background track change and retry')})()
