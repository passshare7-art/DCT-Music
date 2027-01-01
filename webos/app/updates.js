const Updates=(()=>{
 const current='0.1.21';
 const base='https://raw.githubusercontent.com/passshare7-art/DCT-Music/webos-standalone/webos/';
 const valid=v=>typeof v==='string'&&/^(0|[1-9]\d{0,5})\.(0|[1-9]\d{0,5})\.(0|[1-9]\d{0,5})$/.test(v);
 function newer(a,b){
  if(!valid(a)||!valid(b))throw Error('Invalid version');
  const x=a.split('.').map(Number),y=b.split('.').map(Number);
  for(let i=0;i<3;i++)if(x[i]!==y[i])return x[i]>y[i];
  return false
 }
 function parse(data){
  const m=JSON.parse(data);
  if(m.id!=='com.dct.music'||typeof m.sha256!=='string'||!/^[a-f0-9]{64}$/.test(m.sha256)||typeof m.notes!=='string'||!valid(m.version))throw Error('Invalid update');
  if(!newer(m.version,current))return null;
  return {version:m.version,notes:m.notes.slice(0,450),ipkHash:m.sha256,ipkUrl:base+'DCT-Music-webOS-'+m.version+'.ipk'}
 }
 let active=null,checking=false;
 function card(title,version,actions,lines,note=''){
  menu(title,actions);
  const panel=$('#choices'),info=$('#choice-info');
  panel.classList.add('release');
  panel.setAttribute('aria-label',title);
  $('#release-version').textContent=version;
  $('#release-note').textContent=note;
  info.textContent='';
  if(Array.isArray(lines)){
   const heading=document.createElement('b');heading.textContent='What’s new';info.appendChild(heading);
   for(const line of lines){const row=document.createElement('span');row.textContent=line;info.appendChild(row)}
  }else info.textContent=lines;
  $('#versions').lastChild.focus();
  panel.scrollTop=0
 }
 function offer(m){
  const lines=m.notes.trim().split(/\n+|\.\s+(?=[A-Z])/).filter(Boolean);
  card('Update available',current+'  →  '+m.version,[
   ['Update Now',()=>install(m)],
   ['Remind Me Later',()=>store.set('dct.later',Date.now()+86400000)]
  ],lines.length&&lines.length<=4?lines.map(t=>/[.!?]$/.test(t)?t:t+'.'):m.notes,'Installing the update may interrupt playback.')
 }
 function fallback(m){
  card('Check your installation','Version '+m.version,[['Close',()=>{}]],'');
  const info=$('#choice-info');
  info.textContent='Check your installed version first. If needed, scan to download '+m.version+' and install over the existing app.';
  const qr=qrcode(0,'M');qr.addData(m.ipkUrl);qr.make();
  const div=document.createElement('div');div.innerHTML=qr.createImgTag(5,20);info.appendChild(div)
 }
 function install(m){
  if(active)return;
  const B=window.webOSServiceBridge||window.PalmServiceBridge;
  if(!B)return fallback(m);
  let bridge,timer;
  function done(ok){
   if(active!==bridge)return;
   active=null;clearTimeout(timer);try{bridge.cancel()}catch(e){}
   if(ok)toast('Update installed. Reopen DCT Music.');else fallback(m)
  }
  try{
   bridge=new B();active=bridge;saveSession();toast('Requesting update from Homebrew Channel…');
   timer=setTimeout(()=>done(false),120000);
   bridge.onservicecallback=raw=>{
    if(active!==bridge)return;
    try{
     const r=JSON.parse(raw);
     if(r.returnValue===false||r.errorCode)return done(false);
     if(r.finished===true)return done(true);
     if(typeof r.progress==='number'&&r.progress%25===0)toast('Updating · '+r.progress+'%')
    }catch(e){done(false)}
   };
   bridge.call('luna://org.webosbrew.hbchannel.service/install',JSON.stringify({id:'com.dct.music',ipkUrl:m.ipkUrl,ipkHash:m.ipkHash,subscribe:true}))
  }catch(e){if(bridge)done(false);else fallback(m)}
 }
 async function check(manual=false){
  if(active||checking)return toast(active?'Update already requested':'Checking for updates…');
  checking=true;
  if(manual)toast('Checking for updates…');
  try{
   const m=parse(await DCT.call('request',{url:base+'latest.json'}));
   if(!m){
    if(manual&&$('#choices').hidden&&$('#setup').hidden)card('You’re up to date','Version '+current,[['Done',()=>{}]],'This TV has the latest version of DCT Music.');
    return
   }
   if(!manual&&store.get('dct.later',0)>Date.now())return;
   if(!$('#choices').hidden||!$('#setup').hidden||(!manual&&(!$('#settings').hidden||!audio.paused))){
    toast('Update '+m.version+' available in Settings');return
   }
   offer(m)
  }catch(e){if(manual)toast('Could not verify the update. Try again later.')}
  finally{checking=false}
 }
 return {current,check,parse,newer}
})();
