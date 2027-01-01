'use strict';
const http=require('http'),https=require('https'),os=require('os'),crypto=require('crypto'),URL=require('url').URL;
const id='com.dct.music.bridge',service=new (require('webos-service'))(id);
let session;
function method(name,fn){
 service.register(name,async m=>{
  try { m.respond({returnValue:true,data:await fn(m.payload)}); }
  catch(e){m.respond({returnValue:false,errorCode:1,errorText:/^HTTP \d{3}$/.test(e.message)?e.message:
   e.code==='ETIMEDOUT'?'Request timeout':/^(ENOTFOUND|EAI_AGAIN)$/.test(e.code)?'DNS failed':
   /CERT|TLS|SSL|SELF_SIGNED/.test(e.code)?'TLS failed':'Connection unavailable'})}
 });
}
function fetchText(p,hops){
 return new Promise((resolve,reject)=>{
  const u=new URL(p.url);if(require('net').isIP(u.hostname)||u.hostname.includes(':'))throw Error();const yt=u.hostname==='music.youtube.com';
  if(u.protocol!=='https:'||u.username||u.password||u.port||hops>4||(!yt&&p.body))throw Error();
  const headers=p.probe?{Range:'bytes=0-63'}:{'Accept-Encoding':'identity'};
  if(yt){headers['User-Agent']='Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 Chrome/126.0.0.0 Safari/537.36';headers.Origin=u.origin;headers['Content-Type']='application/json'}
  const req=https.request({hostname:u.hostname,path:u.pathname+u.search,method:p.body?'POST':'GET',headers,lookup:(host,opts,cb)=>{
   require('dns').lookup(host,4,(e,ip)=>{
    if(e)return cb(e);if(!ip||/^(0|10|127|169\.254|192\.168|172\.(1[6-9]|2\d|3[01])|100\.(6[4-9]|[7-9]\d|1[01]\d|12[0-7])|2[2-5]\d)\./.test(ip))return cb(Error());
    if(opts&&opts.all)cb(null,[{address:ip,family:4}]);else cb(null,ip,4)
   })
  }},r=>{
   if(r.statusCode>=300&&r.statusCode<400&&r.headers.location){
    r.destroy();const next=Object.assign({},p,{url:new URL(r.headers.location,u).href});if(r.statusCode===303)delete next.body;try{resolve(fetchText(next,hops+1))}catch(e){reject(e)}return
   }
   if(r.statusCode>=300){reject(Error('HTTP '+r.statusCode));r.destroy();return}
   const finishProbe=()=>({hex:Buffer.concat(chunks).slice(0,64).toString('hex'),bytes:Number((r.headers['content-range']||'').split('/')[1]||(r.statusCode===200?r.headers['content-length']:0))||0});
   let n=0,chunks=[];
   r.on('error',reject).on('data',c=>{
    if(p.probe){chunks.push(c.slice(0,64));if((n+=c.length)>=38){resolve(finishProbe());r.destroy()}return}
    if((n+=c.length)>6000000){reject(Error());r.destroy();return}
    chunks.push(c)
   }).on('end',()=>resolve(p.probe?finishProbe():Buffer.concat(chunks).toString('utf8')))
  });
  req.on('error',reject);req.setTimeout(12000,()=>req.destroy(Object.assign(Error(),{code:'ETIMEDOUT'})));req.end(p.body||undefined)
 })
}

// Keep the large guest HTML and renderer trees out of Luna messages.
function compact(page){
 const out=[];
 function walk(o){
  if(!o||typeof o!=='object')return;
  if(o.continuationCommand||o.nextContinuationData){out.push({continuationCommand:o.continuationCommand,nextContinuationData:o.nextContinuationData});return}
  const r=o.musicTwoRowItemRenderer||o.musicResponsiveListItemRenderer;
  if(!r){Object.keys(o).forEach(k=>walk(o[k]));return}
  const cols=(r.flexColumns||[]).map(c=>(c.musicResponsiveListItemFlexColumnRenderer||{}).text);
  const title=r.title||cols[0]||{},nav=r.navigationEndpoint||(title.runs||[])[0]&&title.runs[0].navigationEndpoint||{};
  const art=((r.thumbnailRenderer||r.thumbnail||{}).musicThumbnailRenderer||{}).thumbnail||{};
  const simple=t=>({simpleText:t&&(t.simpleText||(t.runs||[]).map(x=>x.text).join(''))||''});
  out.push({musicResponsiveListItemRenderer:{title:simple(title),subtitle:simple(r.subtitle||cols[1]),flexColumns:cols.slice(0,3).map(t=>({musicResponsiveListItemFlexColumnRenderer:{text:simple(t)}})),fixedColumns:r.fixedColumns,playlistItemData:{videoId:(r.playlistItemData||{}).videoId},navigationEndpoint:{browseEndpoint:{browseId:(nav.browseEndpoint||{}).browseId},watchEndpoint:{videoId:(nav.watchEndpoint||{}).videoId}},thumbnail:{musicThumbnailRenderer:{thumbnail:{thumbnails:(art.thumbnails||[]).slice().sort((a,b)=>(b.width||0)-(a.width||0)).slice(0,1)}}}}})
 }
 walk(page);return out
}
method('request',async p=>{
 const body=await fetchText(p,0);
 if(p.probe||new URL(p.url).hostname!=='music.youtube.com')return body;
 if(!p.body)return (body.match(/"(?:INNERTUBE_API_KEY|INNERTUBE_CLIENT_VERSION|VISITOR_DATA)"\s*:\s*"[^"]+"/g)||[]).slice(0,12).join(',');
 const data=JSON.parse(body);if(data.error)throw Error('HTTP '+data.error.code);
 return JSON.stringify(compact(data))
});

function stop(){
 if(!session)return;
 const s=session;session=null;
 if(typeof clearTimeout==='function'){if(s.pairTimer)clearTimeout(s.pairTimer);if(s.maxTimer)clearTimeout(s.maxTimer)}
 try{s.server.close()}catch(e){}
 if(s.server.closeAllConnections)try{s.server.closeAllConnections()}catch(e){}
 else if(s.sockets)s.sockets.forEach(sock=>{try{sock.destroy()}catch(e){}});
}
method('close',p=>{if(session&&session.remote&&session.key!==p.key)return false;stop();return true});
method('poll',p=>{
 if(!session||session.key!==p.key)return null;
 if(session.remote){
  session.state=p.state;session.last=Date.now();
  return {connected:!!session.connected,commands:session.commands.splice(0)}
 }
 const v=session.value;if(v)stop();return v||''
});
method('pair',(p={})=>new Promise((resolve,reject)=>{
 stop();
 const lan=[].concat(...Object.values(os.networkInterfaces())).find(x=>!x.internal&&/^(10\.|192\.168\.|172\.(1[6-9]|2\d|3[01])\.)/.test(x.address));
 if(!lan)throw Error();
 const path='/'+crypto.randomBytes(24).toString('hex'),key=crypto.randomBytes(20).toString('hex');
 const nonce=crypto.randomBytes(24).toString('hex');
 const remote=p.remote===true;
 const page=remote?require('fs').readFileSync(__dirname+'/remote.html','utf8').replace(/NONCE/g,nonce):'';
 let host;const sockets=new Set();
 const server=http.createServer((r,w)=>{
  w.setHeader('Cache-Control','no-store');w.setHeader('Referrer-Policy','no-referrer');w.setHeader('Content-Security-Policy',"default-src 'none';style-src 'unsafe-inline';form-action 'self';frame-ancestors 'none'");
  if(!session||session.key!==key||r.headers.host!==host||r.url!==path){w.writeHead(404);return w.end()}
  w.setHeader('Content-Type','text/html;charset=utf-8');
  if(remote){
   w.setHeader('Content-Security-Policy',"default-src 'none';script-src 'nonce-"+nonce+"';connect-src 'self';style-src 'unsafe-inline';frame-ancestors 'none';form-action 'none'");
   if(r.method==='GET')return w.end(page);
   if(r.headers.origin!=='http://'+host){w.writeHead(403);return w.end()}
  }
  if(r.method==='GET')return w.end('<meta name="viewport" content="width=device-width,initial-scale=1"><style>body{background:#14141b;color:white;font:18px system-ui;margin:10%}input,button{width:100%;padding:15px;border:0;border-radius:12px;margin:12px 0;font:inherit}button{background:#fa4761;color:white}</style><h2>DCT Music</h2>Trusted Wi-Fi only · HTTP is unencrypted<form method="post"><input type="hidden" name="nonce" value="'+nonce+'"><input type="url" required autocomplete="off" name="link" placeholder="HTTPS manifest or playlist"><button>Send to TV</button></form>');
  if(r.method!=='POST'||(r.headers.origin&&r.headers.origin!=='null'&&r.headers.origin!=='http://'+host)||Number(r.headers['content-length'])>16000){w.writeHead(403);return w.end("Request rejected. Scan a fresh TV code and use the original page.")}
  let size=0,parts=[],tooBig=false;
  r.on('data',c=>{if((size+=c.length)>16000){tooBig=true;w.writeHead(413);w.end();r.destroy();return}parts.push(c)}).on('end',()=>{
   if(tooBig)return;
   const fields=require('querystring').parse(Buffer.concat(parts).toString('utf8'));
   if(fields.nonce!==nonce){w.writeHead(403);return w.end('Pairing expired. Scan a new code on your TV.')}
   if(remote){
    if(!session||session.key!==key||Date.now()-session.last>15000){w.writeHead(410);return w.end()}
    const {cmd,arg}=fields;
    if(typeof arg!=='string'||arg.length>100||typeof cmd!=='string'||!/^($|prev|next|play|add|remove|seek|search|stop)$/.test(cmd)){w.writeHead(400);return w.end()}
    if(cmd&&session.commands.length>=8){w.writeHead(429);return w.end()}
    if(cmd)session.commands.push({cmd,arg});
    session.connected=true;
    w.setHeader('Content-Type','application/json');return w.end(JSON.stringify(session.state||{}))
   }
   const v=fields.link;
   if(!session||session.key!==key||session.value||typeof v!=='string'||!/^https:\/\//.test(v))return w.end('Invalid or expired');
   session.value=v;w.end('Sent. Confirm on your TV.')
  })
 });
 server.on('connection',sock=>{sockets.add(sock);sock.on('close',()=>sockets.delete(sock))});
 server.on('error',reject);server.listen(0,lan.address,()=>{
  host=lan.address+':'+server.address().port;
  const pairTimer=setTimeout(()=>{if(session&&session.key===key&&!session.connected)stop()},180000);
  const maxTimer=remote?setTimeout(()=>{if(session&&session.key===key)stop()},7200000):null;
  session={server,key,remote,commands:[],last:Date.now(),sockets,pairTimer,maxTimer};
  resolve({key,url:'http://'+host+path});
 })
}));
method('google',p=>new Promise((ok,no)=>{
 if(!p||typeof p!=='object')return no(Error());
 const query=require('querystring'),form={device:{client_id:p.client,scope:'https://www.googleapis.com/auth/youtube.readonly'},token:{client_id:p.client,client_secret:p.secret,device_code:p.code,grant_type:'urn:ietf:params:oauth:grant-type:device_code'},revoke:{token:p.token}};
 form.refresh={client_id:p.client,client_secret:p.secret,refresh_token:p.refresh,grant_type:'refresh_token'};
 const paths={refresh:'/token',device:'/device/code',token:'/token',revoke:'/revoke'};
 const api=['channels','videos','playlists','playlistItems'].includes(p.action);
 if(!api&&!Object.keys(paths).includes(p.action))return no(Error());
 const params={part:'snippet',maxResults:50,pageToken:p.page||undefined};
 if(!p.page)delete params.pageToken;
 if(p.action==='playlists'||p.action==='channels')params.mine='true';else if(p.action==='videos')params.myRating='like';else if(api){if(!p.query||!p.query.playlistId)return no(Error());params.playlistId=p.query.playlistId}
 const r=https.request({hostname:api?'www.googleapis.com':'oauth2.googleapis.com',path:api?'/youtube/v3/'+p.action+'?'+query.stringify(params):paths[p.action],method:api?'GET':'POST',headers:api?{Authorization:'Bearer '+p.token}:{'Content-Type':'application/x-www-form-urlencoded'}},res=>{
 let n=0,chunks=[];
 res.on('error',no).on('data',c=>{if((n+=c.length)>6000000){no(Error());res.destroy();return}chunks.push(c)}).on('end',()=>{try{const o=JSON.parse(Buffer.concat(chunks).toString('utf8')||'{}');if(api||!['token','refresh'].includes(p.action))delete o.refresh_token;ok(o)}catch(e){no(e)}})
 });r.on('error',no);r.setTimeout(12000,()=>r.destroy(Error()));r.end(api?undefined:query.stringify(form[p.action]))
}));
