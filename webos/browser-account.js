// Run with Playwright and Chromium. No real Google credentials or internet calls.
const {chromium}=require('playwright'),assert=require('node:assert/strict'),path=require('path');
(async()=>{
 const browser=await chromium.launch({executablePath:process.env.CHROME||'/usr/bin/chromium',args:['--no-sandbox']});
 try{
 const page=await browser.newPage(),errors=[];
 page.on('pageerror',e=>errors.push(e.message));
 await page.route('**/*',r=>{
  const u=new URL(r.request().url());
  if(u.origin==='https://test.invalid'&&/^\/[\w.-]+$/.test(u.pathname))return r.fulfill({path:path.resolve('app',u.pathname.slice(1))});
  return r.abort()
 });
 await page.addInitScript(()=>{
  window.webOSServiceBridge=class{
   cancel(){}
   call(url,raw){
    const p=JSON.parse(raw),s={title:'Artist',categoryId:'10',channelTitle:'Artist - Topic'};
    const reply={
     device:{verification_url:'https://www.google.com/device',user_code:'TEST',device_code:'demo',expires_in:300},
     token:{access_token:'fake-access',refresh_token:'fake-refresh',expires_in:3600},
     refresh:p.refresh==='fake-refresh'?{access_token:'new-access',expires_in:3600}:{error:'invalid_grant'},
     channels:{items:[{snippet:{title:'Test channel'}}]},
     playlists:{items:[{id:p.page?'b':'a',snippet:{title:'List'}}],nextPageToken:p.page?'':'more'},
     videos:{items:[{id:'1',snippet:s},{id:'2',snippet:{...s,categoryId:'20'}}]},
     revoke:{}
    }[p.action];
    setTimeout(()=>this.onservicecallback(JSON.stringify({returnValue:!!reply,data:reply})),5)
   }
  }
 });
 await page.goto('https://test.invalid/index.html');
 await page.waitForFunction(()=>typeof showSetup==='function',null,{timeout:4000});
 await page.evaluate(()=>showSetup());
 await page.fill('#cid','fixture');await page.fill('#cs','fake-secret');await page.click('#connect');
 await page.waitForSelector('#qr img',{timeout:3000});
 await page.waitForFunction(()=>DCT.account().lastSync>0,null,{timeout:8500});
 assert(await page.evaluate(()=>DCT.account().persisted));
 assert(!await page.evaluate(()=>JSON.stringify(localStorage).includes('fake-')));
 await page.reload();await page.waitForFunction(()=>DCT.account().lastSync>0,null,{timeout:4000});
 assert.equal(await page.evaluate(()=>DCT.account().channel),'Test channel');
 assert.equal(await page.evaluate(async()=>(await DCT.api('getPlaylists')).playlists.playlist.length),3);
 assert.equal(await page.evaluate(async()=>(await DCT.api('getPlaylist',{id:'g:LL'})).playlist.entry.length),1);
 await page.evaluate(()=>DCT.disconnect());await page.reload();
 assert.equal(await page.evaluate(()=>AccountVault.read()),null);
 assert.deepEqual(errors,[]);
 console.log('PASS QR, encrypted persistence, reopen, refresh, playlist paging, music filter and disconnect')
 }finally{await browser.close()}
})().catch(e=>{console.error(e);process.exitCode=1})
