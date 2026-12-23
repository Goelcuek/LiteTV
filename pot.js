const fs=require('fs'),vm=require('vm'),{chromium}=require('playwright-core');
const A='app/src/main/assets/';
vm.runInThisContext(['lib.min.js','shim.js','core.min.js','litetv.js'].map(f=>fs.readFileSync(A+'solver/'+f,'utf8')).join('\n;\n'));
const src=fs.readFileSync('app/src/main/java/dev/litetv/net/PoTokens.kt','utf8');
const KEY=src.match(/GOOGLE_API_KEY = "(.*?)"/)[1],RK=src.match(/REQUEST_KEY = "(.*?)"/)[1];
const CH="Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.3";
const UA="Mozilla/5.0 (DirectFB; Linux x86_64) Cobalt/4.13031-qa (unlike Gecko) Starboard/1";
const jnn=async(m,b)=>(await fetch('https://www.youtube.com/api/jnn/v1/'+m,{method:'POST',headers:{'User-Agent':CH,'content-type':'application/json+protobuf','x-goog-api-key':KEY,'x-user-agent':'grpc-web-javascript/0.1'},body:b})).json();
const b64=s=>Buffer.from(s.replace(/-/g,'+').replace(/_/g,'/').replace(/\./g,'='),'base64');
(async()=>{
  const raw=await jnn('Create',JSON.stringify([RK]));
  const d=typeof raw[1]==='string'?JSON.parse(Buffer.from(b64(raw[1]).map(x=>x+97)).toString()):raw[0];
  const fs1=i=>(d[i]||[]).find(x=>typeof x==='string')||null;
  const ch={messageId:d[0],interpreterJavascript:{privateDoNotAccessOrElseSafeScriptWrappedValue:fs1(1),privateDoNotAccessOrElseTrustedResourceUrlWrappedValue:fs1(2)},interpreterHash:d[3],program:d[4],globalName:d[5],clientExperimentsStateBlob:d[7]};
  const b=await chromium.launch({executablePath:'/usr/bin/google-chrome',headless:true}); const p=await (await b.newContext({userAgent:CH})).newPage();
  await p.route('**/*',r=>r.fulfill({contentType:'text/html',body:fs.readFileSync(A+'po_token.html','utf8')}));
  await p.goto('https://www.youtube.com/');
  const resp=await p.evaluate(async c=>{const r=await runBotGuard(c);window.sig=r.webPoSignalOutput;return r.botguardResponse},ch);
  const it=await jnn('GenerateIT',JSON.stringify([RK,resp])); console.log('integrity token',!!it[0],'ttl',it[1]);
  const pot=async id=>Buffer.from(await p.evaluate(([t,i])=>Array.from(obtainPoToken(window.sig,new Uint8Array(t),new TextEncoder().encode(i))),[[...b64(it[0])],id])).toString('base64').replace(/\+/g,'-').replace(/\//g,'_');
  const page=await (await fetch('https://www.youtube.com/tv',{headers:{'User-Agent':UA}})).text();
  const vis=page.match(/"visitorData":"(.*?)"/)[1], js=await (await fetch('https://www.youtube.com'+page.match(/"player_url":"(.*?)"/)[1].replace(/\\\//g,'/').replace('-tcl',''))).text();
  const sts=+js.match(/(?:signatureTimestamp|sts):(\d+)/)[1]; const potV=await pot(vis), potVd=await pot(decodeURIComponent(vis));
  let pre=null;
  for(const [id,name] of [['dQw4w9WgXcQ','normal'],['XqZsoesa55w','kids: baby shark'],['e_04ZrNroTo','kids: wheels on the bus']]) for(const usePot of [false,true]){
    const potId=await pot(id);
    const body={context:{client:{clientName:'TVHTML5',clientVersion:'5.20260901',clientScreen:'WATCH',userAgent:UA,hl:'en',gl:'US',utcOffsetMinutes:0,visitorData:vis}},videoId:id,contentCheckOk:true,racyCheckOk:true,playbackContext:{contentPlaybackContext:{html5Preference:'HTML5_PREF_WANTS',signatureTimestamp:sts}}};
    if(usePot)body.serviceIntegrityDimensions={poToken:potId};
    const r=await (await fetch('https://www.youtube.com/youtubei/v1/player?prettyPrint=false',{method:'POST',headers:{'content-type':'application/json','User-Agent':UA,'X-Youtube-Client-Name':'7','X-Youtube-Client-Version':'5.20260901','X-Goog-Visitor-Id':vis,Origin:'https://www.youtube.com',Referer:'https://www.youtube.com/tv'},body:JSON.stringify(body)})).json();
    const f=[...(r.streamingData?.formats||[]),...(r.streamingData?.adaptiveFormats||[])];
    console.log('==',name,'player pot',usePot,r.playabilityStatus?.status,r.playabilityStatus?.reason||'',f.length,'formats');
    for(const itag of [18,137,140]){const x=f.find(y=>y.itag===itag);if(!x)continue; const q=x.url?null:new URLSearchParams(x.signatureCipher||x.cipher),base=x.url||q.get('url'),u0=new URL(base),n=u0.searchParams.get('n');
      const o=JSON.parse(ltvSolve([{type:'n',challenges:[n]},{type:'sig',challenges:[q?q.get('s'):'x']}],js,pre)); pre=pre||o.preprocessed_player;
      let u=base+(q?'&sig='+encodeURIComponent(o.responses[1].data[q.get('s')]):''); u=u.replace(/([?&])n=[^&]+/,'$1n='+encodeURIComponent(o.responses[0].data[n]));
      const t=async u=>(await fetch(u,{headers:{Range:'bytes=0-1023'}})).status;
      console.log('  itag',itag,'plain',await t(u),'pot(visitor)',await t(u+'&pot='+encodeURIComponent(potV)),'pot(visitor decoded)',await t(u+'&pot='+encodeURIComponent(potVd)),'pot(video)',await t(u+'&pot='+encodeURIComponent(potId)));
    }
  }
  await b.close();
})().catch(e=>{console.log('ERR',e.stack);process.exit(0)});
