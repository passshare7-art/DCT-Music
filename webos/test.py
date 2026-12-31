import json, pathlib,subprocess
from playwright.sync_api import sync_playwright
subprocess.run('ffmpeg -loglevel error -y -f lavfi -i anullsrc=r=44100:cl=stereo -t 8 -c:a flac /tmp/test.flac',shell=True,check=True)
with sync_playwright() as w:
 b=w.chromium.launch(args=['--no-sandbox'])
 p=b.new_page(viewport={'width':1600,'height':900});p.set_default_timeout(3500)
 p.on('pageerror',lambda e:print('ERROR',e))
 def intercept(r):
  u=r.request.url
  if not u.startswith('https:'):return r.continue_()
  h={'Access-Control-Allow-Origin':'*'}
  if 'test.invalid' in u:
   if '/audio' in u:return r.fulfill(path='/tmp/test.flac',content_type='audio/flac',headers=h)
   data={'name':'Test fixture'} if 'manifest' in u else {'tracks':[{'id':'x','title':'Playback test','artist':'Fixture'}]} if 'search' in u else {'streams':[{'url':'https://test.invalid/audio'}]}
   return r.fulfill(json=data,headers=h)
  r.abort()
 p.route('**/*',intercept)
 p.goto(pathlib.Path('app/index.html').resolve().as_uri());p.wait_for_timeout(400)
 print(p.locator('body').inner_text()[:280])
 p.click('[data-act=settings]');p.click('#manage');p.wait_for_timeout(350);p.screenshot(path='/tmp/setup.png')
 p.fill('#link','https://test.invalid/config/manifest.json');p.click('#apply');p.wait_for_timeout(400);p.click('#dismiss');p.click('[data-act=settings-close]')
 print(p.evaluate('DCT.addons.length'))
 print(p.evaluate("""async()=>{let t=(await DCT.api('search3',{query:'Playback'})).searchResult3.song[0];let u=await DCT.resolve(t);return [t.title,u,await DCT.verify(u)]}"""))
 p.evaluate("location.hash='#/album/'+encodeURIComponent('a:'+DCT.addons[0].key+':x')");p.wait_for_timeout(400);print(p.locator('body').inner_text()[:240])
 p.click('[data-act=play-list]');p.wait_for_timeout(650);print(p.evaluate('[document.querySelector("audio").currentTime,document.querySelector("audio").paused]'))
 b.close()
