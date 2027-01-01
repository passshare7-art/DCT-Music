const assert=require('node:assert/strict'),fs=require('fs'),vm=require('vm');
const html=fs.readFileSync('app/index.html','utf8'),noop=()=>{};
const memory=new Map();
global.localStorage={getItem:k=>memory.get(k),setItem:(k,v)=>memory.set(k,v)};global.window={};
function client(){return new Function(fs.readFileSync('app/music.js','utf8')+';return DCT')()}
const song=title=>({id:title,title,artist:'Singer'}),seed=song('Start');
const P={queue:[seed],i:0},nodes={},element=()=>({focus:noop,appendChild(b){this.firstChild=b}});
let timer,paused=false,loaded=-1,actions;
const c={listenAudio:noop,P,cur:()=>P.queue[P.i],noteSongs:noop,toast:noop,renderQueue:noop,loadAt:i=>loaded=i,document:{createElement:element},$:k=>nodes[k]||(nodes[k]=element()),autoEpoch:0,sleepStopped:false,audio:{pause(){paused=true}},setTimeout:(f,d)=>timer={f,d},clearTimeout:()=>timer=null,api:async()=>({searchResult3:{song:[seed,song('New'),song('New'),{...song('Other'),artist:'Else'}]}})};
vm.runInNewContext(html.slice(html.indexOf('let choiceId='),html.indexOf('function onKeyDown')),c);
c.menu=(title,items)=>actions=Object.fromEntries(items);
(async()=>{
 await c.extendMix();assert.equal(loaded,1);assert.equal(P.queue.length,2);
 c.queueActions(song('Next'));actions['Play next']();assert.equal(P.queue[1].title,'Next');
 c.editUpcoming(1);actions['Move down']();assert.equal(P.queue[2].title,'Next');
 c.editUpcoming(2);actions['Move up']();c.editUpcoming(1);actions['Remove from queue']();assert.equal(P.queue.length,2);
 c.setSleep(15);assert.equal(timer.d,900000);c.setSleep(0);assert.equal(timer,null);
 P.queue=[seed];loaded=-1;const pending=c.extendMix();c.setSleep(60);timer.f();await pending;assert(paused);assert.equal(loaded,-1);
 assert(client().savePick(seed,{source:'two',id:'a:two:12',direct:'https://secret.invalid'}));
 assert(!memory.get('dct.picks').includes('secret'));
 const m=client();for(const key of ['one','two'])m.addons.push({key,on:true,url:'https://'+key+'.invalid/manifest.json'});
 global.fetch=async u=>{const host=new URL(u).hostname;return Response.json({tracks:[{...seed,id:12,url:'https://'+host+'/audio.flac'}]})};
 assert.equal(await m.resolve(seed),'https://two.invalid/audio.flac');
 assert.equal(await m.resolve(seed,null,null,['two']),'https://one.invalid/audio.flac');
 console.log('PASS artist mix, queue actions, sleep during lookup, saved pick and source fallback')
})()
