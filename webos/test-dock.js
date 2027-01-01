const fs=require('fs'),vm=require('vm'),assert=require('node:assert/strict');
const h=fs.readFileSync('app/index.html','utf8');
const active={id:'one',title:'Example'},P={queue:[active,{id:'two'}],i:0},audio={currentTime:94,paused:false,ended:false};
const old=P.queue;
let calls=0,open=false,queue=false;
const c={audio,P,cur:()=>P.queue[P.i],dctFailed:false,dctLoading:false,setNP:v=>open=v,setQueue:v=>queue=v,queueOpen:()=>queue,loadAt:()=>calls++,noteSongs:()=>{},syncModes:()=>{}};
vm.runInNewContext(h.slice(h.indexOf('function reopenTrack'),h.indexOf('let dctLoading=')),c);
for(const paused of [false,true]){
 open=false;audio.paused=paused;c.playList([{...active}]);
 assert(open);assert.equal(calls,0);assert.equal(P.queue,old);assert.equal(audio.currentTime,94);assert.equal(audio.paused,paused)
}
queue=true;c.reopenTrack(active);assert(!queue);
c.dctLoading=true;c.playList([active]);assert.equal(calls,0);c.dctLoading=false;
c.dctFailed=true;c.playList([active]);assert.equal(calls,1);c.dctFailed=false;
audio.ended=true;c.playList([active]);assert.equal(calls,2);
audio.ended=false;c.playList([{id:'two'}]);assert.equal(calls,3);
const dock=h.split('<footer id="dock"')[1].split('</footer>')[0];
for(const act of ['np','prev','toggle','next','queue'])assert(dock.includes('data-act="'+act+'"'));
for(const sync of ['js-art','js-title','js-sub','js-cur','js-dur','seek-fill'])assert(dock.includes(sync));
assert.equal(h.split('<script>')[0].match(/<audio\b/g).length,1);
console.log('PASS dock markup, one audio element, preserved time/queue on playing and paused re-entry, no reload in flight, failed/ended retry and new track')
assert.equal((dock.match(/class="js-seek"/g)||[]).length,1);
assert(dock.indexOf('js-title')<dock.indexOf('js-seek')&&dock.indexOf('js-seek')<dock.indexOf('data-act="prev"'));
assert.equal((h.split('<script>')[0].match(/class="js-seek"/g)||[]).length,2);
assert(h.includes('if(generation!==accentGeneration)return;'));
console.log('PASS floating dock layout order, dual sliders, artwork race guard')
assert(h.includes('width:69vw;height:10.4vh'));
assert(h.includes('#dock .seek{position:absolute'));
assert(h.includes("go($('#dock .js-seek'))"));
