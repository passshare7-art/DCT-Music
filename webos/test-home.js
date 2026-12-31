const fs=require('fs'),assert=require('node:assert/strict'),vm=require('vm');
const db=new Map();global.localStorage={getItem:k=>db.get(k),setItem:(k,v)=>db.set(k,v)};global.window={};
const DCT=new Function(fs.readFileSync('app/music.js','utf8')+';return DCT')();
const service=fs.readFileSync('svc/main.js','utf8');
const compact=new Function(service.slice(service.indexOf('function compact'),service.indexOf("method('request'"))+';return compact')();
const html=fs.readFileSync('app/index.html','utf8');
const view={},controls={},ctx={DCT,view,api:DCT.api,document:{},focusables:()=>[],alive:()=>true,rowArrows:()=>{},rowWrap:s=>s,albumCard:t=>t.title,empty:(...a)=>a.join(' '),$:id=>controls[id]={},showSetup:()=>{}};
const run=vm.runInNewContext('('+html.slice(html.indexOf('async function viewListen'),html.indexOf('/* A row with a scroll'))+')',ctx);
(async()=>{
 global.fetch=async()=>new Response('bad',{status:403});
 await run(1);assert.match(view.innerHTML,/HTTP 403/);assert.match(view.innerHTML,/Retry/);
 global.fetch=async u=>u.includes('apple.com')?Response.json({feed:{results:[{id:'7',name:'Sample track',artistName:'Fixture'}]}}):new Response('no',{status:503});
 await run(2);assert.match(view.innerHTML,/Sample track/);
 global.fetch=async()=>{throw Error()};await run(3);assert.match(view.innerHTML,/India .saved./);
 DCT.retry();
 const page=compact({nested:[{musicResponsiveListItemRenderer:{flexColumns:[{musicResponsiveListItemFlexColumnRenderer:{text:{runs:[{text:'Guest sample',navigationEndpoint:{watchEndpoint:{videoId:'xyz'}}}]}}}]}}]});
 global.fetch=async u=>u.endsWith('.com/')?new Response('"INNERTUBE_API_KEY":"demo","INNERTUBE_CLIENT_VERSION":"v"'):Response.json(page);
 await run(4);assert.match(view.innerHTML,/Guest sample/);assert.doesNotMatch(view.innerHTML,/Retry/);
 console.log('PASS mocked Home: 403 diagnostic, fallback, cached rows, compact response & recovery')
})().catch(e=>{console.error(e);process.exit(1)})
