const fs=require('fs'),assert=require('node:assert/strict'),vm=require('vm');
const h=fs.readFileSync('app/index.html','utf8');
let frames=[],writes=0;
const clock={hasAttribute:()=>false,set textContent(x){writes++;this.v=x},get textContent(){return this.v}};
const fills=['dock','seek'].map(id=>({parentNode:{id},style:{}})),slider={value:0};
const lens={style:{}},dockLens={style:{}},dockSlider={value:0};const elements={'.seek-lens':[lens,dockLens],'.js-cur':[clock],'.js-dur':[{}],'.js-seek':[slider,dockSlider],'.seek-fill':fills};
const c={document:{hidden:false},audio:{currentTime:20},$$:k=>elements[k],fmt:Math.floor,cur:()=>({}),dur:()=>100,dctLoading:false,dragging:false,syncLyrics:()=>{},requestAnimationFrame:fn=>frames.push(fn)};
vm.runInNewContext(h.slice(h.indexOf('const clocks='),h.indexOf('function markCurrent()')),c);
for(let i=0;i<50;i++)c.scheduleProgress();
assert.equal(frames.length,1);frames.shift()();assert.equal(slider.value,200);
c.audio.currentTime=20.25;c.paintProgress();assert.equal(writes,1);
assert(fills.every(f=>f.style.transform.endsWith('scaleX(0.2025)')));
c.dragging=true;c.audio.currentTime=70;c.paintProgress();assert.equal(slider.value,203);
c.dragging=false;c.paintProgress();assert.equal(slider.value,700);
assert.equal(lens.style.transform,'translateX(70%)');
for(const f of [0,0.5,1]){c.setSeek(f);assert.equal(lens.style.transform,'translateX('+(f*100)+'%)');assert(fills.every(x=>x.style.transform.endsWith('scaleX('+f+')')))}
c.document.hidden=true;c.scheduleProgress();assert.equal(frames.length,0);
const rows=[0,1,2,3].map(i=>({offsetTop:i*20,offsetHeight:20,classList:{toggle(k,v){this[k]=v}}}));
Object.assign(c,{lyData:{synced:true,offset:0,lines:rows.map((_,i)=>({t:i*5}))},lyRows:rows,lyIdx:-1,lyIntro:null,lyDots:[],inLyrics:()=>true,$:()=>({clientHeight:80})});
vm.runInNewContext(h.slice(h.indexOf('function syncLyrics('),h.indexOf('/* Slide the player')),c);
for(const time of [0,6,16,1]){c.audio.currentTime=time;c.syncLyrics(time===0);assert.deepEqual(rows.map(r=>r.classList.on),rows.map((_,i)=>i===Math.floor(time/5)))}
console.log('PASS coalesced events, clock writes, dock sync, seek, hidden screen, lyric jumps')
assert.equal(dockLens.style.transform,lens.style.transform);assert.equal(dockSlider.value,slider.value);
