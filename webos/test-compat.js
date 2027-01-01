const assert=require('node:assert/strict'),fs=require('fs'),vm=require('vm');
const html=fs.readFileSync('app/index.html','utf8');
const events={},el=()=>({addEventListener:(n,f)=>events[n]=f,focus(){},appendChild(b){this.firstChild=b}});
const slider=el(),writes=[],nodes={},$=k=>nodes[k]||(nodes[k]=el());
const track={id:"fixture",title:'Gehra Hua',artist:'Arijit Singh'};
let loaded;
global.window={};global.localStorage={getItem:()=>null,setItem:()=>{}};
const m=new Function(fs.readFileSync('app/music.js','utf8')+';return DCT')();
m.addons.push({on:true,key:'fixture',url:'https://test.invalid/manifest.json'});
global.fetch=async()=>Response.json({tracks:[{...track,id:'1',duration:'3:40'}]});
assert(m.match(track,{...track,title:'Arijit Singh - Gehra Hua (Official Video)'}));
assert.equal(m.match(track,{...track,title:'Gehra Hua Remix'}),0);
const ctx={listenAudio:()=>{},window:el(),document:{createElement:el},$,P:{i:0,queue:[track]},cur:()=>track,DCT:m,loadAt:i=>loaded=i,setNP(){},sliders:[slider],clocks:[],dur:()=>200,setSeek(){},scheduleProgress(){},clearTimeout,setTimeout,dragging:false,dragT:null,dctSeq:1,dctLoading:false,dctFailed:false,audio:{set currentTime(t){writes.push(t)}},fmt:String};
function run(a,b){assert(html.includes(a));vm.runInNewContext(html.slice(html.indexOf(a),html.indexOf(b,html.indexOf(a))),ctx)}
run('let pendingSeek=','audio.volume = Math.max');
events.pointerdown();for(let i=0;i<=500;i++){slider.value=i;events.input()}
assert.deepEqual(writes,[]);events.pointerup();events.change();assert.deepEqual(writes,[100]);
events.pointerdown();events.input();events.pointercancel();events.pointerup();assert.equal(writes.length,1);
run('let choiceId=','function onKeyDown');
(async()=>{await $('#choose-track').onclick();$('#versions').firstChild.onclick();assert.equal(loaded,0);assert.equal($('#choices').hidden,true);assert.equal(ctx.P.queue[0].duration,220);console.log('PASS seek, cancellation, matching and choice flow')})()
