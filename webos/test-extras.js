const fs=require('fs'),vm=require('vm'),assert=require('node:assert/strict');
const h=fs.readFileSync('app/index.html','utf8'),noop=()=>{};
function deck(){return {paused:false,currentTime:0,volume:.8,readyState:4,addEventListener:noop,pause(){this.paused=true},play(){this.paused=false;return Promise.resolve()},removeAttribute(){this.src=''},load:noop}}
const one=deck(),two=deck(),song={title:'Sample',artist:'Artist',id:'1'},url='https://example.invalid/file';
let tick,mode=3,plays,now=0;
const ctx={document:{createElement:()=>two,body:{classList:{add:noop}}},window:{},audio:one,store:{get:()=>mode},P:{i:0,queue:[{},song]},dur:()=>100,setInterval:f=>tick=f,clearInterval:noop,dctSeq:1,DCT:{preload:async()=>url},playbackStarted:noop,scheduleProgress:noop};
vm.createContext(ctx);vm.runInContext(h.slice(h.indexOf('const spareEl='),h.indexOf("listenAudio('seeking'")),ctx);
(async()=>{
 ctx.primeDeck(song);await Promise.resolve();one.currentTime=97;ctx.blend();await new Promise(setImmediate);two.currentTime=1.5;tick();
 assert.equal(one.volume,.4);assert.equal(two.volume,.4);ctx.activateDeck(song,url);assert.equal(ctx.audio,two);assert.equal(two.volume,.8);assert(one.paused);
 mode=1;ctx.primeDeck(song);await Promise.resolve();ctx.blend();assert(one.paused);ctx.activateDeck(song,url);assert.equal(ctx.audio,one);
 const memory={};class Clock extends Date{static now(){return now}}
 const c={audio:one,cur:()=>song,Date:Clock,listenAudio:noop,store:{get:(k,d)=>memory[k]||d,set:(k,v)=>memory[k]=v},dctSeq:1,dctLoading:false,dctFailed:false,dur:()=>120,DCT:{get:()=>[]},toast:noop,api:async()=>({searchResult3:{song:[song,song]}}),playList:t=>plays=t};
 vm.createContext(c);vm.runInContext(h.slice(h.indexOf('function monthKey('),h.indexOf('function transitionMenu(')),c);
 one.paused=false;for(let i=0;i<=40;i++){now=i*1000;one.currentTime=i;c.recordTime()}
 const row=memory['dct.stats'][c.monthKey()][0];assert.equal(row.plays,1);assert.equal(row.sec,40);
 await c.dailyMix();assert.equal(plays.length,1);
 global.window={};global.localStorage={getItem:()=>null};
 const client=new Function(fs.readFileSync('app/music.js','utf8')+';return DCT')();
 const flac=fs.readFileSync('/tmp/test.flac'),sr=(flac[18]<<12)|(flac[19]<<4)|(flac[20]>>4),samples=((flac[21]&0xf)*2**32)+flac.readUInt32BE(22),total=Math.round((samples/sr)*100000);
 global.fetch=async()=>new Response(flac,{headers:{'Content-Range':'bytes 0-63/'+total}});
 assert.match(await client.verify(url),/16 bit · 44.1 kHz · ~800 kbps avg/);
 console.log('PASS crossfade, gapless handoff, monthly stats, daily mix and FLAC bitrate')
})()
