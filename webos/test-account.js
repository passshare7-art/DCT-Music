const fs=require('fs'),assert=require('node:assert/strict');
let saved,mode='ok',revoked=false,refreshed=0,access='',poll=0;
const db={transaction(){
 const tx={objectStore:()=>({
  put:r=>{saved=structuredClone(r);return {}},
  get:()=>({result:structuredClone(saved)}),
  clear:()=>{saved=null;return {}}
 })};
 queueMicrotask(()=>tx.oncomplete());return tx
}};
const indexedDB={open(){const r={result:db};queueMicrotask(()=>r.onsuccess());return r}};
global.window={crypto:global.crypto,indexedDB};
global.localStorage={getItem:()=>null};
const mock=async p=>{
 switch(p.action){
 case 'device':return {device_code:'demo',user_code:'code',verification_url:'https://www.google.com/device',expires_in:300};
 case 'token':if(!poll++)return {error:'authorization_pending'};return {access_token:access='short',refresh_token:'long-private-value',expires_in:3600};
 case 'refresh':assert.equal(p.refresh,'long-private-value');refreshed++;return mode==='expired'?{error:'invalid_grant'}:{access_token:access='reopened',expires_in:3600};
 case 'revoke':revoked=true;return {};
 }
 assert.equal(p.token,access);
 if(mode==='401'){mode='ok';return {error:{code:401}}}
 if(p.action==='playlists')return {items:[{id:p.page?'b':'a',snippet:{title:'List'}}],nextPageToken:p.page?'':'more'};
 if(p.action==='channels')return {items:[{snippet:{title:'Channel'}}]};
 if(p.action==='videos')return {items:['10','20'].map(categoryId=>({id:categoryId,snippet:{categoryId,title:'Test'}}))};
 throw Error('unexpected request')
};
function client(){
 const code=fs.readFileSync('app/vault.js','utf8')+'\n'+fs.readFileSync('app/music.js','utf8').replace("return call('google',p)",'return mock(p)');
 return new Function('mock','indexedDB','setTimeout',code+';return DCT')(mock,indexedDB,queueMicrotask)
}
(async()=>{
 let app=client();
 async function login(){await app.signIn('fixture','fixture-secret',(url,code)=>{assert.equal(code,'code');assert(url.startsWith('https://'))})}
 await login();assert(app.account().persisted);assert.equal(saved.key.extractable,false);
 assert(!Buffer.from(saved.bytes).includes('long-private-value'));
 app=client();assert(await app.restoreAccount());assert.equal(app.account().channel,'Channel');assert.equal(refreshed,1);
 assert.equal((await app.api('getPlaylists')).playlists.playlist.length,3);
 assert.equal((await app.api('getPlaylist',{id:'g:LL'})).playlist.entry.length,1);
 mode='401';await app.syncAccount();assert.equal(refreshed,2);
 await app.disconnect();assert(revoked);assert(!saved);assert(!await client().restoreAccount());
 await login();mode='expired';app=client();await assert.rejects(app.restoreAccount());assert(!saved);assert(!app.account().connected);
 window.indexedDB=null;app=client();await login();assert(!app.account().persisted);assert(app.account().connected);
 console.log('PASS device flow, encryption, restore, refresh, paging, likes, revoke, expiry and session fallback')
})()
