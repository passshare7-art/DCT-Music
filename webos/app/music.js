const DCT=(()=>{
'use strict';
const get=(k,d=[])=>JSON.parse(localStorage.getItem('dct.'+k)||'null')||d;
const put=(k,v)=>localStorage.setItem('dct.'+k,JSON.stringify(v));
const addons=get('sources'),library=get('lists'),songs=new Map(),cache=new Map(),pending=new Set();
const unique=a=>Array.from(new Map(a.map(t=>[t.id,t])).values());
const remember=t=>{if(!t||!t.id)return t;if(songs.has(t.id))songs.delete(t.id);songs.set(t.id,t);if(songs.size>1500){for(const k of songs.keys()){if(songs.size<=1200)break;if(!/^(g:|b:)/.test(k))songs.delete(k)}}return t};
['recent','stars','lists'].forEach(k=>get(k).forEach(remember));
const safe=x=>{try{let u=new URL(x);if(u.protocol==='https:'&&!u.username&&!u.password)return u.href.replace(/"/g,'%22')}catch(e){}return ''};
function call(name,p={}){
 return new Promise((ok,no)=>{
  const B=window.webOSServiceBridge||window.PalmServiceBridge;
  if(!B)return no(Error('TV service unavailable'));
  const b=new B();pending.add(b);
  const timer=setTimeout(()=>{pending.delete(b);try{b.cancel()}catch(e){}no(Error('TV service timeout'))},18000);
  b.onservicecallback=s=>{clearTimeout(timer);pending.delete(b);try{let r=JSON.parse(s);if(!r.returnValue)no(Error(/^(HTTP \d{3}|DNS failed|TLS failed|Request timeout|Connection unavailable)$/.test(r.errorText)?r.errorText:'Service unavailable'));else ok(r.data)}catch(e){no(Error('Invalid service response'))}};
  b.call('luna://com.dct.music.bridge/'+name,JSON.stringify(p))
 })
}
async function request(url,body,probe=false){
 if(!safe(url))throw Error('HTTPS required');
 if(window.webOSServiceBridge||window.PalmServiceBridge)return call('request',{url,body,probe});
 const c=new AbortController(),timer=setTimeout(()=>c.abort(),12000);
 try{let r=await fetch(url,{signal:c.signal,credentials:'omit',method:body?'POST':'GET',body,headers:probe?{Range:'bytes=0-63'}:body?{'Content-Type':'application/json'}:{}});
 if(!r.ok)throw Error('HTTP '+r.status);
 if(!probe)return await r.text();
 const reader=r.body&&r.body.getReader?r.body.getReader():null,head=[];let got=0;
 if(reader){while(got<64){const {done,value}=await reader.read();if(done||!value)break;const take=value.subarray(0,64-got);head.push(take);got+=take.length}try{reader.cancel()}catch(e){}}
 const buf=new Uint8Array(got);let off=0;for(const p of head){buf.set(p,off);off+=p.length}
 return {hex:Array.from(buf,x=>x.toString(16).padStart(2,'0')).join(''),bytes:Number((r.headers.get('content-range')||'').split('/')[1]||(r.status===200?r.headers.get('content-length'):0))||0}
 }finally{clearTimeout(timer)}
}
const json=async u=>JSON.parse(await request(u));
let boot;
async function ytm(path,params){
 const root='https://music.youtube.com/';
 if(!boot)boot=request(root).then(s=>{
 const val=k=>(s.match(new RegExp('"'+k+'"\\s*:\\s*"([^"]+)"'))||[])[1];
 const key=val('INNERTUBE_API_KEY'),clientVersion=val('INNERTUBE_CLIENT_VERSION');
 if(!key||!clientVersion)throw Error('Music catalogue unavailable');
 return {key,client:{clientName:'WEB_REMIX',clientVersion,visitorData:val('VISITOR_DATA'),hl:'en',gl:get('region','IN')}}}).catch(e=>{boot=null;throw e});
 const {key,client}=await boot;
 return JSON.parse(await request(root+'youtubei/v1/'+path+'?key='+encodeURIComponent(key),JSON.stringify({context:{client},...params})))
}
const txt=o=>o&&(o.simpleText||(o.runs||[]).map(r=>r.text).join(''))||'';
function parse(o,items=[],next=[]){
 if(!o||typeof o!=='object')return;
 if(o.continuationCommand)next.push(o.continuationCommand.token);
 if(o.nextContinuationData)next.push(o.nextContinuationData.continuation);
 const r=o.musicTwoRowItemRenderer||o.musicResponsiveListItemRenderer;
 if(r){
 const cols=(r.flexColumns||[]).map(x=>(x.musicResponsiveListItemFlexColumnRenderer||{}).text);
 const head=r.title||cols[0],title=txt(head),by=r.subtitle||cols[1],artist=txt(by).split(/\s*[•·]\s*/).filter(x=>{const s=x.trim();return s&&!/^(?:song|video|music video|single|album|playlist|artist|explicit|\d+:\d+|\d+\s*(?:hr|hrs|hour|hours|min|mins|sec|secs)(?:\s+\d+\s*(?:min|mins|sec|secs))?|(?:19|20)\d{2}|\d[\d.,]*[MK]?\s*(?:views?|plays?))$/i.test(s)})[0]||'';
 const nav=r.navigationEndpoint||(((head||{}).runs||[])[0]||{}).navigationEndpoint||{};
 const b=(nav.browseEndpoint||{}).browseId||'',v=(r.playlistItemData||{}).videoId||(nav.watchEndpoint||{}).videoId;
 const a=((r.thumbnailRenderer||r.thumbnail||{}).musicThumbnailRenderer||{}).thumbnail;
 const img=a&&a.thumbnails&&a.thumbnails.slice(-1)[0];
 const id=v?'v:'+v:b?'b:'+b:'';
 const dur=txt((((r.fixedColumns||[])[0]||{}).musicResponsiveListItemFixedColumnRenderer||{}).text);
 if(id&&title&&!/^MPSP/.test(b)&&!/podcast|episode/i.test(txt(by)))items.push(remember({id,title,name:title,artist,album:txt(cols[2]),coverArt:safe(img&&img.url),duration:dur.split(':').reduce((n,x)=>n*60+Number(x),0)||0}));
 return
 }
 Object.values(o).forEach(x=>parse(x,items,next))
}
async function browse(id){
 if(cache.has(id))return cache.get(id);
 let params={browseId:id},out=[],seen=new Set();
 if(id==='FEmusic_charts')params.formData={selectedValues:[get('region','IN')]};
 for(let i=0;i<50;i++){
 const next=[];parse(await ytm('browse',params),out,next);
 if(!id.startsWith('VL')||!next[0]||seen.has(next[0]))break;
 seen.add(next[0]);params={continuation:next[0]}
 }
 const results=unique(out);if(cache.size>32)cache.clear();if(results.length)cache.set(id,results);return results
}
const list=(o,keys)=>Array.isArray(o)?o:keys.map(k=>o&&o[k]).find(Array.isArray)||[];
const blocked=t=>t.drm||t.encrypted||t.decryptionKey||t.isDrm||t.licenseUrl||t.is_drm||t.license_url||t.decryption_key||t.isEncrypted||t.is_encrypted;
function endpoint(a,key,id='',query={}){
 const u=new URL(a.url),path=a[key]||(key==='search'?'search':'stream/{id}');
 if(id==='.'||id==='..')throw Error('Invalid track ID');
 const template=key==='stream'&&!/\{(?:id|trackId|track_id)\}/.test(path)?path.replace(/\/+$/,'')+'/{id}':path;
 u.pathname=u.pathname.replace(/\/manifest\.json$/i,'').replace(/\/$/,'')+'/'+template.replace(/^\/+/,'').replace(/\{(?:id|trackId|track_id)\}/,encodeURIComponent(id));
 Object.entries(query).forEach(([k,v])=>u.searchParams.set(k,v));return u.href
}
const tier=()=>({0:'hi_res',320:'lossless',192:'high',128:'normal'})[JSON.parse(localStorage.getItem('cadence.quality')||'"0"')]||'hi_res';
const options=()=>({quality:tier(),atmos:'none'});
const direct=t=>safe(t.streamURL||t.streamUrl||t.stream_url||t.directUrl||t.direct_url||t.mediaUrl||t.media_url||t.downloadUrl||t.download_url||t.dataUrl||t.url);
const needsHeaders=t=>[t.headers,t.requestHeaders,t.request_headers].some(h=>h&&Object.keys(h).length);
async function addonJSON(url){
 const raw=String(await request(url)).trim();
 if(/^</.test(raw))throw Error('HTML instead of JSON');
 let out;
 try{out=JSON.parse(raw)}catch(e){throw Error('Invalid JSON')}
 if(!out||typeof out!=='object')throw Error('Invalid response');
 if(out.success===false||out.ok===false||out.error){
  const code=Number(out.statusCode||out.status||out.code||(out.error||{}).code);
  throw Error(Number.isInteger(code)&&code>=400&&code<=599?'HTTP '+code:'Add-on rejected request')
 }
 return out
}
const rawID=t=>[t.id,t.trackId,t.track_id,t.videoId,t.video_id].find(x=>typeof x==='number'||(typeof x==='string'&&x.trim()));
const trackName=t=>t.title||t.name||t.trackName||t.track_name||t.track_title;
async function find(a,q,fields={}){
 if(!a.on||a.until>Date.now())return [];
 const o=await addonJSON(a.catalog?a.url:endpoint(a,'search','',{...options(),q,...fields})).catch(e=>{if(e.message==='HTTP 429')a.until=Date.now()+60000;throw e});
 const keys=['tracks','songs','results','items','data'];
 const payload=o.data||o;
 if(blocked(o)||blocked(payload))throw Error('Protected stream');
 const rows=list(payload,keys);
 const usable=rows.filter(t=>t&&!blocked(t)&&trackName(t)&&(rawID(t)!=null||(!needsHeaders(t)&&direct(t))));
 if(rows.length&&!usable.length)throw Error(rows.some(t=>t&&blocked(t))?'Protected stream':'Missing track ID or title');
 return usable.map(t=>{
 const raw=String(rawID(t)==null?'':rawID(t)),artist=t.artistName||t.artist||t.artists||t.artist_name||'';
 const title=String(trackName(t));
 return remember({id:'a:'+a.key+':'+(raw||title),raw,source:a.key,title,name:title,artist:Array.isArray(artist)?artist.filter(Boolean).map(x=>typeof x==='object'?(x.name||x.artistName||''):x).filter(Boolean).join(', '):typeof artist==='object'?(artist.name||artist.artistName||''):String(artist),album:t.albumName||t.album_name||(t.album&&typeof t.album==='object'?t.album.name||'':String(t.album||'')),duration:seconds(t.durationSec||t.durationSeconds||Number(t.durationMs||t.duration_ms)/1000||t.duration),coverArt:safe(t.artworkURL||t.artworkUrl||t.albumArtworkURL||t.cover||t.thumbnail||t.image),direct:needsHeaders(t)?'':direct(t)})
 }).filter(t=>!a.catalog||(t.title+' '+t.artist).toLowerCase().includes(q.toLowerCase()))
}
async function install(link){
 const u=new URL(link.trim());
 if(!safe(u.href))throw Error('Use a valid HTTPS URL');
 if(/(^|\.)youtube\.com$/.test(u.hostname)){
 const id='VL'+(u.searchParams.get('list')||'');if(id.length<5)throw Error('Playlist link required');
 const items=await browse(id);if(!items.length)throw Error('No public tracks found');
 const title='Playlist · '+items[0].title;
 const t=remember({id:'b:'+id,title,name:title,coverArt:items[0].coverArt,artist:items.length+' items'});
 library.splice(0,library.length,...unique([t,...library]));put('lists',library);return
 }
 if(!/\.json$/i.test(u.pathname))u.pathname=u.pathname.replace(/\/$/,'')+'/manifest.json';
 if(addons.some(a=>a.url===u.href))throw Error('Already installed');
 const m=await json(u.href),catalog=/catalog\.json$/i.test(u.pathname);
 if(!catalog&&!(m.name||m.id||(m.manifest||{}).name))throw Error('Unrecognized manifest');
 let a={key:Date.now().toString(36),url:u.href,catalog,name:String(m.name||u.hostname).slice(0,50),on:true};
 for(let k of ['search','stream']){
 const p=(m.endpoints||{})[k];if(typeof p==='string'&&/^\/?[\w/{}.-]+$/.test(p)&&!p.includes('..'))a[k]=p
 }
 addons.push(a);put('sources',addons)
}
function seconds(v){
 if(/^\d{1,3}(:\d{1,2}){1,2}$/.test(v))return v.split(':').reduce((n,x)=>60*n+Number(x),0);
 const n=Number(v);return n>20000?n/1000:n>0?n:0
}
const normalize=x=>String(x||'').normalize('NFKC').toLowerCase().replace(/[’‘'\u200b]/g,'').replace(/[.,:!()"“”\[\]–—|/_-]/g,' ').replace(/\s+/g,' ').trim();
const credits=x=>String(x||'').replace(/\s*-\s*Topic$/i,'').split(/[,;&•]|\s+(?:and|feat\.?|ft\.?|x)\s+/i).map(normalize).filter(Boolean);
const edition=/\b(remix|live|cover|slowed|reverb|nightcore|karaoke|acoustic|instrumental|reprise|unplugged|sped up|lo[ -]?fi|mashup|remaster(?:ed)?)\b/i;
function splitFilm(raw){
 const text=String(raw||'').trim();
 const m=text.match(/^(.+?)\s*(?:[(\[]\s*from\s+|[-–—|]\s*from\s+)(.+)$/i);
 if(!m||edition.test(m[2]))return {title:text,film:''};
 let film=m[2].trim();
 if(/^[([]/.test(text.slice(m[1].length).trim()))film=film.replace(/[)\]]\s*$/,'');
 film=film.replace(/^["“‘']|["”’']$/g,'').trim();
 return film?{title:m[1].trim(),film}:{title:text,film:''}
}
function display(t){
 if(!t)return {title:'Not playing',album:''};
 if(t.radio)return {title:t.title,album:t.album||''};
 const part=splitFilm(t.title);
 return {title:part.title||t.title,album:part.film||(normalize(t.album)!==normalize(t.title)?t.album:'')||''}
}
function cleanTitle(x){
 let title=splitFilm(x).title;
 for(let i=0;i<4;i++){
 const old=title;
 title=title.replace(/\s*[(\[]\s*(?:from\s+|feat\.?\s+|ft\.?\s+)[^)\]]+[)\]]\s*$/i,m=>edition.test(m)?m:'')
 .replace(/\s*(?:[[(]|[-–—|:])\s*(?:official\s+)?(?:music video|audio|video|lyrics?|lyric video|lyrical video|full song)(?:\s+hd)?\s*[)\]]?\s*$/i,'')
 .replace(/\s*[-–—|]\s*from\s+.+$/i,m=>edition.test(m)?m:'').trim();
 if(title===old)break
 }
 return title
}
function titleFor(t){
 const bare=cleanTitle(t.title),parts=bare.split(/\s+[-–—|]\s+/);
 if(parts.length===2&&credits(t.artist).includes(normalize(parts[0])))return parts[1];
 return bare
}
function match(t,s){
 const x=normalize(titleFor(t)),y=normalize(titleFor(s));
 if(!x||x.replace(/ /g,'')!==y.replace(/ /g,''))return 0;
 const filmA=splitFilm(t.title).film,filmB=splitFilm(s.title).film;
 if(filmA&&filmB&&normalize(filmA)!==normalize(filmB))return 0;
 const a=credits(t.artist),b=credits(s.artist);
 const shared=a.filter(n=>b.some(m=>m===n||(n.length>=6&&n.replace(/ /g,'')===m.replace(/ /g,''))));
 if(a.length&&b.length&&!shared.length)return 0;
 const diff=t.duration&&s.duration?Math.abs(t.duration-s.duration):null;
 if(diff!==null&&diff>12)return 0;
 const albumA=normalize(filmA||t.album),albumB=normalize(filmB||s.album);
 const sameAlbum=albumA&&albumB&&albumA===albumB;
 if(x!==y&&(!shared.length||(!sameAlbum&&(diff===null||diff>4))))return 0;
 if(!shared.length&&!sameAlbum&&(diff===null||diff>4))return 0;
 return (x===y?10:8)+shared.length*3+(diff!==null&&diff<4?2:0)+(sameAlbum?3:0)
}
async function alternatives(t){
 const q=titleFor(t);
 const enabled=addons.filter(a=>a.on&&!(a.until>Date.now()));
 const groups=await Promise.all(enabled.map(async a=>{
  try{return (await find(a,q)).slice(0,10).map(track=>({track,provider:a.name||'Source',score:match(t,track)}))}
  catch(e){return []}
 }));
 return [].concat(...groups).sort((x,y)=>y.score-x.score).slice(0,20)
}
const recentMatches=new Map();
function selectTrack(a,t){
 const k=JSON.stringify([a.key,tier(),t.title,t.artist,t.album,t.duration]);
 const prev=recentMatches.get(k);
 if(prev&&prev.until>Date.now())return prev.promise;
 const entry={until:Date.now()+60000};
 if(recentMatches.size>=60)recentMatches.delete(recentMatches.keys().next().value);
 recentMatches.set(k,entry);
 entry.promise=lookupTrack(a,t).then(hit=>{
  if((hit.direct||!hit.raw)&&recentMatches.get(k)===entry)recentMatches.delete(k);
  return hit
 },err=>{if(recentMatches.get(k)===entry)recentMatches.delete(k);throw err});
 return entry.promise
}
function prepare(t){
 if(!t||t.source||!t.title||/^private:/.test(t.id))return;
 const a=addons.find(x=>x.on);
 if(a&&!a.catalog&&!(a.until>Date.now()))return selectTrack(a,t).catch(()=>null)
}
async function lookupTrack(a,t){
 const title=titleFor(t),artists=String(t.artist||'').split(/[,;&•]/).map(n=>n.trim()).filter(Boolean),artist=artists[0]||'';
 const film=splitFilm(t.title).film;
 const queries=new Set([title,(title+' '+artist).trim(),(title+' '+(artists[1]||'')).trim(),film?title+' '+film:'',t.title].filter(Boolean));
 let count=0;
 for(const q of queries){
  if(a.until>Date.now())throw Error('HTTP 429');
  const fields=q===title||q===t.title?{}:{title,artist:q.slice(title.length+1)};
  const hits=await find(a,q,q===title+' '+film?{}:fields);
  count+=hits.length;
  const ranked=hits.map(track=>({track,score:match(t,track)})).filter(x=>x.score).sort((a,b)=>b.score-a.score);
  if(ranked.length){
   const tied=ranked.filter(r=>r.score===ranked[0].score);
   if(new Set(tied.map(r=>normalize(r.track.artist)+'|'+normalize(r.track.album))).size>1)throw Error('Different recordings found');
   return ranked[0].track
  }
 }
 throw Error(count?'Different recording · try Search by title':'No add-on results · try Search by title')
}
function bestThumbnail(t){return (Object.values(t||{}).sort((a,b)=>(b.width||0)-(a.width||0))[0]||{}).url}
function artwork(id,size=480){
 const original=safe(id);if(!original)return '';
 const u=new URL(original);
 if(u.search||u.hash)return original;
 const n=size>=600?1200:size>=300?600:size>=120?300:100;
 if(/(^|\.)mzstatic\.com$/i.test(u.hostname))
  u.pathname=u.pathname.replace(/\/\d+x\d+(bb|cc|sr)(\.[a-z]+)$/i,'/'+n+'x'+n+'$1$2');
 else if(/(^|\.)googleusercontent\.com$|(^|\.)ggpht\.com$/i.test(u.hostname))
  u.pathname=u.pathname.replace(/=w\d+-h\d+(?=-|$)/,'=w'+n+'-h'+n);
 return u.href
}
function savePick(original,track){
 if(/^private:/.test(original.id)||!original.id||!track.id||!track.source||/https?:/i.test(original.id+track.id))return false;
 try{
 const rows=get('picks').filter(r=>r.from!==original.id);
 rows.unshift({from:original.id,to:track.id,source:track.source});
 put('picks',rows.slice(0,150));return true
 }catch(e){return false}
}
let warm;
function config(){return tier()+'|'+addons.filter(a=>a.on).map(a=>a.key).join(',')}
async function preload(t){
 if(!t||t.radio||!t.title||!addons.some(a=>a.on))return;
 const job={t,config:config(),until:Date.now()+35000};warm=job;
 job.ready=lookupStream(t,x=>job.hit=x).catch(()=>null);return job.ready
}
async function resolve(t,onMatch,stage,skip=[]){
 const job=warm;warm=null;
 if(job&&job.t===t&&!skip.length&&job.until>Date.now()&&job.config===config()){
  const u=await job.ready;
  if(u&&job.hit&&job.config===config()){
   if(stage)stage('stream');if(onMatch)onMatch(job.hit);return u
  }
 }
 return lookupStream(t,onMatch,stage,skip)
}
async function lookupStream(t,onMatch,stage,skip=[]){
 let issue='Install a compatible add-on in Settings';
 const pick=get('picks').find(r=>r.from===t.id);
 const enabled=addons.filter(x=>x.on&&!skip.includes(x.key));
 const preferred=pick?pick.source:t.source;
 enabled.sort((a,b)=>Number(b.key===preferred)-Number(a.key===preferred));
 let priority=0;
 for(let a of enabled){
 let phase='Search';
 try{
 if(a.until>Date.now())throw Error('HTTP 429');
 if(stage)stage('match');
 let s;
 if(pick&&pick.source===a.key)s=(await find(a,titleFor(t))).find(x=>x.id===pick.to);
 if(!s)s=t.source===a.key&&(t.raw||t.direct)?t:await selectTrack(a,t);
 phase='Stream';
 if(stage)stage('stream');
 if(s.direct){if(onMatch)onMatch(s);return s.direct}
 if(!s.raw)throw Error('Invalid track ID');
 const res=await addonJSON(endpoint(a,'stream',s.raw,options())),d=res.data||res;
 if(blocked(res)||blocked(d))throw Error('Protected stream');
 if(needsHeaders(res)||needsHeaders(d))throw Error('Custom headers required');
 const nested=list(d,['streams','sources']);
 const items=nested.length?nested:d.stream?[].concat(d.stream):[d];
 const candidates=items.map(x=>typeof x==='string'?{url:x}:x).filter(x=>x&&!blocked(x)&&direct(x)&&!needsHeaders(x));
 const isLossless=x=>/\b(flac|wav|alac)\b/i.test([x.codec,x.format,x.mimeType,x.quality,direct(x)].filter(Boolean).join(' '));
 const wantHi=tier()==='hi_res'||tier()==='lossless';
 candidates.sort((x,y)=>(Number(y.bitDepth||0)-Number(x.bitDepth||0))||(wantHi?Number(isLossless(y))-Number(isLossless(x)):0)||(Number(y.sampleRate||0)-Number(x.sampleRate||0))||(Number(y.bitrate||0)-Number(x.bitrate||0)));
 if(candidates.length){if(onMatch)onMatch(s);return direct(candidates[0])}
 if(items.some(x=>x&&blocked(x)))throw Error('Protected stream');
 if(items.some(x=>x&&needsHeaders(x)))throw Error('Custom headers required');
 throw Error('No supported audio URL')
 }catch(e){
  if(e.message==='HTTP 429'&&!(a.until>Date.now()))a.until=Date.now()+60000;
  const msg=/^(HTTP \d{3}|Different recordings found|Different recording · try Search by title|No add-on results · try Search by title|DNS failed|TLS failed|Request timeout|Connection unavailable|TV service timeout|TV service unavailable|Invalid service response|Service unavailable|Invalid JSON|HTML instead of JSON|Invalid response|Add-on rejected request|Missing track ID or title|Invalid track ID|Protected stream|Custom headers required|No supported audio URL)$/.test(e.message)?e.message:e.name==='AbortError'?'Request timeout':'Connection or response error';
  const rank=phase==='Stream'?3:/^(Different recording|No add-on results)/.test(msg)?1:2;
  if(rank>priority){priority=rank;issue=phase+' · '+msg}
 }
 }
 throw Error(issue)
}
async function verify(u,duration=0){
 const info=await request(u,null,true),h=info.hex||info;
 if(typeof h!=='string')return '';
 let label='';
 if(h.startsWith('664c6143')&&h.length>=52&&(parseInt(h.slice(8,10),16)&127)===0){
  const n=parseInt(h.slice(36,44),16),rate=n>>>12,samples=parseInt(h.slice(43,52),16);
  if(!rate)return '';
  if(samples)duration=samples/rate;
  label='FLAC · '+(1+((n>>4)&31))+' bit · '+rate/1000+' kHz'
 }else if(h.startsWith('4f676753'))label=h.includes('4f70757348656164')?'Opus':h.includes('766f72626973')?'Vorbis':'Ogg';
 else if(h.startsWith('52494646')&&h.slice(16,24)==='57415645'){
  label='WAV';
  if(h.slice(24,32)==='666d7420'&&h.length>=72){
   const le=(i,n)=>parseInt(h.slice(i,i+n).match(/../g).reverse().join(''),16);
   label+=' · '+le(68,4)+' bit · '+le(48,8)/1000+' kHz'
  }
 }else if(h.slice(8,16)==='66747970')label='MP4 container';
 else if(/^ff(f|e)[ab23]/.test(h))label='MP3';
 if(label&&info.bytes>0&&duration>0&&isFinite(duration))label+=' · ~'+Math.round(info.bytes*8/duration/1000)+' kbps avg';
 return label
}
const home=['recent','newest','frequent','random'];
let auth=null,expiry=0,renewing=null,persisted=false,channel='',lastSync=0;
function account(){return {connected:!!auth||!!googleToken,persisted,channel,lastSync}}
async function saveAuth(n){
 persisted=false;
 if(!auth||!auth.refresh)return;
 try{
  await AccountVault.write(auth,()=>n===googleSession);
  if(n===googleSession)persisted=true
 }catch(e){}
}
async function authorize(result,n){
 if(n!==googleSession)throw Error('Cancelled');
 if(!result.access_token){
  if(result.error==='invalid_grant')await disconnect(false);
  throw Error('Reconnect YouTube')
 }
 googleToken=result.access_token;expiry=Date.now()+Math.max(1,(Number(result.expires_in)||3600)-90)*1000;
 if(result.refresh_token){auth.refresh=result.refresh_token;await saveAuth(n)}
}
async function ensureToken(){
 if(googleToken&&Date.now()<expiry)return;
 if(!auth||!auth.refresh)throw Error('Reconnect YouTube');
 if(!renewing){
  const n=googleSession;
  const pending=google({action:'refresh',...auth}).then(result=>authorize(result,n));
  renewing=pending;
  try{await pending}finally{if(renewing===pending)renewing=null}
 }else await renewing
}
async function syncAccount(){
 const n=googleSession;
 const [profile,all]=await Promise.all([pages('channels',{}),pages('playlists',{})]);
 if(n!==googleSession)throw Error('Cancelled');
 channel=profile[0]&&profile[0].snippet&&profile[0].snippet.title||'YouTube';
 for(const id of songs.keys())if(id.startsWith('g:'))songs.delete(id);
 googleLists=[{id:'g:LL',name:'Liked music',title:'Liked music'},...all.filter(x=>x&&x.id&&x.snippet).map(x=>({id:'g:'+x.id,name:x.snippet.title||'',title:x.snippet.title||'',coverArt:safe(bestThumbnail(x.snippet.thumbnails))}))];
 googleLists.forEach(remember);lastSync=Date.now()
}
async function restoreAccount(){
 const n=googleSession;
 let value;
 try{value=await AccountVault.read()}catch(e){return false}
 if(!value||n!==googleSession||auth)return false;
 auth=value;persisted=true;
 await syncAccount();return true
}

let googleToken='',googleSession=0,googleLists=[];
async function google(p){return call('google',p)}
async function signIn(client,secret,notify){
 if(auth||googleToken)throw Error('Disconnect first');const session=++googleSession;
 const info=await google({action:'device',client});
 if(session!==googleSession||!info.device_code)throw Error('Device approval unavailable');
 const expires=Date.now()+info.expires_in*1000;
 notify(info.verification_url||info.verification_uri,info.user_code);
 let interval=Math.max(info.interval||5,5);
 while(Date.now()<expires&&session===googleSession){
  await new Promise(done=>setTimeout(done,interval*1000));
  if(session!==googleSession)throw Error('Cancelled');
  const result=await google({action:'token',client,secret,code:info.device_code});
  if(session!==googleSession)throw Error('Cancelled');
  if(result.error==='slow_down'){interval+=5;continue}
  if(result.error==='authorization_pending')continue;
  if(!result.access_token)throw Error('Authorization failed');
  auth={client,secret};
  await authorize(result,session);
  await syncAccount();return
 }
 throw Error('Authorization expired')
}
async function pages(resource,query){
 let page='',rows=[],session=googleSession;
 do{
 await ensureToken();
 if(session!==googleSession)throw Error('Cancelled');
 let data=await google({action:resource,token:googleToken,query,page});
 if(data.error&&data.error.code===401&&session===googleSession){
  expiry=0;await ensureToken();
  if(session!==googleSession)throw Error('Cancelled');
  data=await google({action:resource,token:googleToken,query,page})
 }
 if(data.error||session!==googleSession)throw Error('Reconnect YouTube');
 rows.push(...(data.items||[]));page=data.nextPageToken
 }while(page&&rows.length<5000);
 return rows
}
async function personal(id){
 const n=googleSession;
 if(id==='g:LL'){
  const liked=await pages('videos',{});
  if(n!==googleSession)return [];
  return liked.filter(x=>x&&x.snippet&&String(x.snippet.categoryId)==='10').map(x=>{
   const s=x.snippet;
   return remember({id:'private:'+x.id,title:s.title,name:s.title,artist:(s.channelTitle||'').replace(/ - Topic$/,''),coverArt:safe(bestThumbnail(s.thumbnails))})
  })
 }
 const rows=await pages('playlistItems',{playlistId:id.slice(2)});
 if(n!==googleSession)return [];
 return rows.filter(x=>x&&x.snippet&&x.snippet.resourceId&&x.snippet.resourceId.videoId).map(x=>{
 const s=x.snippet,t={id:'private:'+s.resourceId.videoId,title:s.title,name:s.title,artist:(s.videoOwnerChannelTitle||'').replace(/ - Topic$/,''),coverArt:safe(bestThumbnail(s.thumbnails))};
 return remember(t)
 })
}
async function disconnect(revoke=true){
 recentMatches.clear();
 const token=auth&&auth.refresh||googleToken,wasSaved=persisted;
 googleToken='';googleSession++;auth=null;expiry=0;renewing=null;persisted=false;channel='';lastSync=0;warm=null;
 googleLists=[];
 for(const id of songs.keys())if(/^(g:|private:)/.test(id))songs.delete(id);
 let failed=false;
 try{await AccountVault.clear()}catch(e){failed=wasSaved}
 if(revoke&&token)try{const result=await google({action:'revoke',token});if(result.error)failed=true}catch(e){failed=true}
 if(failed)throw Error('Disconnect incomplete')
}

const diagnostics={};
function reason(e){
 const msg=String(e.message);
 return /^(HTTP [0-9]{3}|TV service unavailable|TV service timeout|Service unavailable|Music catalogue unavailable|Invalid service response)$/.test(msg)?msg:'Network or response error'
}
async function india(){
 const data=await json('https://rss.marketingtools.apple.com/api/v2/in/music/most-played/25/songs.json');
 const rows=data.feed.results.filter(x=>x.id&&x.name).map(x=>remember({id:'in:'+x.id,title:x.name,name:x.name,artist:x.artistName||'',coverArt:safe(x.artworkUrl100)}));
 if(rows.length){try{put('lastIndia',{time:Date.now(),rows})}catch(e){}}
 return rows
}
function retry(){boot=null;cache.clear();Object.keys(diagnostics).forEach(k=>delete diagnostics[k])}
async function api(method,p={}){
 const t=songs.get(p.id),fav=get('stars');
 if(/^private:/.test(p.id)&&['scrobble','star','unstar'].includes(method))return {};
 switch(method){
 case 'getAlbumList2':{
 const i=home.indexOf(p.type);let rows=[];
 if(i===0)rows=unique([...googleLists,...library,...get('recent')]);
 else if(i>0){
 try{rows=await browse(['','FEmusic_explore','FEmusic_new_releases','FEmusic_charts'][i]);diagnostics[i]=rows.length?'':'No matching items'}
 catch(e){diagnostics[i]=reason(e)}
 }
 else rows=unique([...library,...fav,...get('recent'),...songs.values()]);
 return {albumList2:{album:rows.slice(p.offset||0,(p.offset||0)+(p.size||20))}}
 }
 case 'getAlbum':case 'getPlaylist':case 'getArtist':{
 const a=t||{id:p.id,name:'Music'},all=p.id.startsWith('g:')?await personal(p.id):p.id.startsWith('b:')?await browse(p.id.slice(2)):[a];
 const song=all.filter(x=>!x.id.startsWith('b:'));
 return {album:{...a,song,songCount:song.length},playlist:{...a,entry:song},artist:{...a,album:all}}
 }
 case 'getPlaylists':return {playlists:{playlist:googleLists.concat(library)}};
 case 'getArtists':return {artists:{index:[{name:'Artists',artist:Array.from(songs.values()).filter(t=>t.id.startsWith('b:UC'))}]}};
 case 'getStarred2':return {starred2:{song:fav}};
 case 'star':if(t)put('stars',unique([t,...fav]));break;
 case 'unstar':put('stars',fav.filter(x=>x.id!==p.id));break;
 case 'scrobble':if(t)put('recent',unique([t,...get('recent')]).slice(0,60));break;
 case 'search3':{
 const q=String(p.query||'').trim();let results=[];
 if(!q||q==='""')results=unique([...fav,...get('recent')]);
 else {
 const groups=await Promise.all([ytm('search',{query:q}).then(o=>{let a=[];parse(o,a);return a}),...addons.map(a=>find(a,q))].map(x=>x.catch(()=>[])));
 results=unique([].concat(...groups))
 }
 const offset=p.songOffset||0;
 return {searchResult3:{song:results.filter(x=>!x.id.startsWith('b:')).slice(offset,offset+(p.songCount||50)),album:results.filter(x=>x.id.startsWith('b:')&&!x.id.startsWith('b:UC')),artist:results.filter(x=>x.id.startsWith('b:UC'))}}
 }
 case 'getLyricsBySongId':{
 if(!t||!t.artist)return {};
 const o=await json('https://lrclib.net/api/get?track_name='+encodeURIComponent(t.title)+'&artist_name='+encodeURIComponent(t.artist));
 const line=(o.syncedLyrics||o.plainLyrics||'').split('\n').map(s=>{const m=s.match(/^\[(\d+):([\d.]+)\](.*)/);return m?{start:(60*+m[1]+ +m[2])*1000,value:m[3]}:{value:s}});
 return {lyricsList:{structuredLyrics:[{synced:!!o.syncedLyrics,line}]}}
 }
 }
 return {}
}
return {display,account,syncAccount,restoreAccount,preload,clearWarm:()=>{warm=null},savePick,alternatives,prepare,artwork,india,diagnostics,retry,signIn,disconnect,api,install,call,addons,resolve,verify,safe,get,put,remember,match}
})();
