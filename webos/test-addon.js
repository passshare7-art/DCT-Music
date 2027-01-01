const assert=require('node:assert/strict'),fs=require('fs');
const code=fs.readFileSync('app/music.js','utf8');
global.localStorage={getItem:()=>null};
const track={id:'yt:1',title:'Veezha Veera (From "OM Chapter 1: Uthiram")',artist:'Singer',duration:215};
const link='https://cdn.invalid/sample.flac';
const answer={data:{tracks:[{track_id:'id/1',track_name:'Veezha Veera',artist_name:'Singer',duration_ms:215000}]}};
let respond;
global.window={PalmServiceBridge:class {
 call(name,p){
  const u=new URL(JSON.parse(p).url),v=respond(u);
  this.onservicecallback(JSON.stringify(v.errorText?{returnValue:false,...v}:{returnValue:true,data:typeof v==='string'?v:JSON.stringify(v)}))
 }
}};
function client(stream='/stream'){
 const d=new Function(code+';return DCT')();
 d.addons.push({key:'one',url:'https://fixture.invalid/profile/manifest.json?cfg=fixture',on:true,stream});
 return d
}
(async()=>{
 for(const stream of ['/stream','stream/','stream/{id}','stream/{track_id}','/stream/{trackId}']){
  let queries=0;
  respond=u=>{
   assert.equal(u.searchParams.get('cfg'),'fixture');
   if(u.pathname==='/profile/search'){
    if(!queries++)return {tracks:[]};
    assert.equal(u.searchParams.get('title'),'Veezha Veera');
    assert.equal(u.searchParams.get('artist'),'Singer');
    return answer
   }
   assert.equal(u.pathname,'/profile/stream/id%2F1');
   return {data:{stream:{stream_url:link}}}
  };
  assert.equal(await client(stream).resolve(track),link);
  assert.equal(queries,2)
 }
 for(const k of ['mediaUrl','downloadUrl','streamURL','direct_url']){
  respond=u=>u.pathname.endsWith('search')?answer:{[k]:link};
  assert.equal(await client().resolve({...track,source:'one'}),link)
 }
 for(const [data,expected] of [['<html>private</html>','Search · HTML instead of JSON'],['bad','Search · Invalid JSON'],[{errorText:'DNS failed'},'Search · DNS failed'],[{errorText:'private URL'},'Search · Service unavailable'],[{errorText:'HTTP 403'},'Search · HTTP 403'],[{error:true,status:429},'Search · HTTP 429']]){
  respond=()=>data;
  await assert.rejects(client().resolve(track),e=>e.message===expected)
 }
 for(const [data,expected] of [[{stream:{stream_url:link,decryption_key:'x'}},'Protected stream'],[{headers:{X:'x'},url:link},'Custom headers required'],[{errorText:'HTTP 404'},'HTTP 404'],[{},'No supported audio URL']]){
  respond=u=>u.pathname.endsWith('search')?answer:data;
  await assert.rejects(client().resolve(track),e=>e.message==='Stream · '+expected)
 }
 console.log('PASS TV bridge search, ID routing, streams, rejection and redaction')
})()
