// Never persist account credentials in preferences or in the pairing service.
const AccountVault=(()=>{
 let db;
 function open(){
  if(!window.indexedDB||!window.crypto||!crypto.subtle)throw Error('No secure storage');
  if(!db)db=new Promise((ok,no)=>{
   const r=indexedDB.open('dct-account',1);
   r.onupgradeneeded=()=>r.result.createObjectStore('auth');
   r.onsuccess=()=>ok(r.result);
   r.onerror=r.onblocked=()=>no(Error('Storage unavailable'))
  });
  return db
 }
 async function transaction(mode,op){
  const d=await open();
  return new Promise((ok,no)=>{
   const tx=d.transaction('auth',mode),req=op(tx.objectStore('auth'));
   tx.oncomplete=()=>ok(req.result);
   tx.onabort=tx.onerror=()=>no(Error('Storage error'))
  })
 }
 async function write(value,valid){
  await open();
  const key=await crypto.subtle.generateKey({name:'AES-GCM',length:256},false,['encrypt','decrypt']);
  const iv=crypto.getRandomValues(new Uint8Array(12));
  const bytes=await crypto.subtle.encrypt({name:'AES-GCM',iv},key,new TextEncoder().encode(JSON.stringify(value)));
  if(valid())await transaction('readwrite',s=>s.put({key,iv,bytes},'youtube'))
 }
 async function read(){
  const row=await transaction('readonly',s=>s.get('youtube'));
  if(!row)return null;
  const bytes=await crypto.subtle.decrypt({name:'AES-GCM',iv:row.iv},row.key,row.bytes);
  return JSON.parse(new TextDecoder().decode(bytes))
 }
 return {write,read,clear:()=>transaction('readwrite',s=>s.clear())}
})();
