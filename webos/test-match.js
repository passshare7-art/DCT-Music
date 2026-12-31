const assert=require('node:assert/strict'),fs=require('fs');
global.window={};global.localStorage={getItem:()=>null};
const m=new Function(fs.readFileSync('app/music.js','utf8')+';return DCT')();
m.addons.push({on:true,key:'fixture',url:'https://test.invalid/manifest.json'});
const source={title:'Gehra Hua',artist:'Shashwat Sachdev, Arijit Singh, Irshad Kamil & Armaan Khan'};
const hit={id:'1',title:'Gehra Hua (From “Dhurandhar”)',artist:'Arijit Singh, Shashwat Sachdev',durationMs:240000};
const queries=[];
global.fetch=async u=>{
 const url=new URL(u);
 if(url.pathname==='/stream/1')return Response.json({url:'https://example.invalid/test.flac'});
 const q=url.searchParams.get('q');queries.push(q);
 return Response.json({tracks:q==='Gehra Hua Shashwat Sachdev'?[hit]:[]})
};
(async()=>{
 assert(m.match(source,hit)>0);
 assert.equal(m.match(source,{...hit,artist:'Other'}),0);
 for(const name of ['remix','live','karaoke','reprise','cover'])assert.equal(m.match(source,{...hit,title:'Gehra Hua '+name}),0);
 assert.equal(await m.resolve(source),'https://example.invalid/test.flac');
 assert.deepEqual(queries,['Gehra Hua','Gehra Hua Shashwat Sachdev']);
 console.log('PASS multi-artist matching, movie suffix, wrong edition rejection and query retry')
})()
