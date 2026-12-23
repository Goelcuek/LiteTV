const fs=require('fs'),vm=require('vm');
const A='app/src/main/assets/solver/';
vm.runInThisContext(['lib.min.js','shim.js','core.min.js','litetv.js'].map(f=>fs.readFileSync(A+f,'utf8')).join('\n;\n'));
const OLD="Mozilla/5.0 (DirectFB; Linux x86_64) Cobalt/4.13031-qa (unlike Gecko) Starboard/1";
const NEW="Mozilla/5.0 (ChromiumStylePlatform) Cobalt/25.lts.30.1034943-gold (unlike Gecko), Unknown_TV_Unknown_0/Unknown (Unknown, Unknown)";
async function one(label,ua,ver,screen){
  const page=await (await fetch('https://www.youtube.com/tv',{headers:{'User-Agent':ua}})).text();
  const pu=(page.match(/"player_url":"(.*?)"/)||[])[1]; const vis=(page.match(/"visitorData":"(.*?)"/)||[])[1];
  const pv=(page.match(/"INNERTUBE_CLIENT_VERSION":"(.*?)"/)||page.match(/"clientVersion":"(.*?)"/)||[])[1];
  const url='https://www.youtube.com'+pu.replace(/\\\//g,'/').replace('-tcl','');
  const js=await (await fetch(url)).text(); const sts=+js.match(/(?:signatureTimestamp|sts):(\d+)/)[1];
  const v=ver||pv;
  const client={clientName:'TVHTML5',clientVersion:v,userAgent:ua,hl:'en',gl:'US',utcOffsetMinutes:0,visitorData:vis}; if(screen)client.clientScreen='WATCH';
  const r=await (await fetch('https://www.youtube.com/youtubei/v1/player?prettyPrint=false',{method:'POST',headers:{'content-type':'application/json','User-Agent':ua,'X-Youtube-Client-Name':'7','X-Youtube-Client-Version':v,'X-Goog-Visitor-Id':vis,'Origin':'https://www.youtube.com','Referer':'https://www.youtube.com/tv'},
    body:JSON.stringify({context:{client},videoId:'dQw4w9WgXcQ',cpn:'abcdefghijklmnop',contentCheckOk:true,racyCheckOk:true,playbackContext:{contentPlaybackContext:{html5Preference:'HTML5_PREF_WANTS',signatureTimestamp:sts}}})})).json();
  const f=[...(r.streamingData?.formats||[]),...(r.streamingData?.adaptiveFormats||[])];
  console.log('==',label,url.split('/player/')[1],'page ver',pv,'used',v,r.playabilityStatus?.status,r.playabilityStatus?.reason||'','n fmts',f.length,'keys',Object.keys(r).join(),'drm',f.filter(x=>x.drmFamilies).length);
  for(const itag of [18,137,140,243]){ const x=f.find(y=>y.itag===itag); if(!x)continue;
    const q=x.url?null:new URLSearchParams(x.signatureCipher||x.cipher); const base=x.url||q.get('url'); const n=new URL(base).searchParams.get('n');
    const o=JSON.parse(ltvSolve([{type:'n',challenges:[n]},{type:'sig',challenges:[q?q.get('s'):'x']}],js,null));
    const nn=o.responses[0].data?.[n],s=q&&o.responses[1].data?.[q.get('s')];
    const mk=(enc,useN,cpn)=>{let u=base; if(q)u+='&'+(q.get('sp')||'signature')+'='+(enc?encodeURIComponent(s):s); if(useN)u=u.replace(/([?&])n=[^&]+/,'$1n='+encodeURIComponent(nn)); if(cpn)u+='&cpn=abcdefghijklmnop'; return u};
    const t=async(u,h={})=>(await fetch(u,{headers:{Range:'bytes=0-1023',...h}})).status;
    if(itag===18||itag===137)console.log(' params',[...new URL(base).searchParams.keys()].join(),'c=',new URL(base).searchParams.get('c'),'cver',new URL(base).searchParams.get('cver'));
    console.log(' itag',itag,'sig',q?q.get('s').length+'->'+s?.length:'none','sp',q?.get('sp'),'n',n,'->',nn,'| app',await t(mk(1,1,1),{'User-Agent':ua}),'noUA',await t(mk(1,1,0)),'rawN',await t(mk(1,0,0)),'range&',await t(mk(1,1,0)+'&range=0-1023'));
  }
}
(async()=>{for(const a of [['app',OLD,'5.20260901',1],['old ua, page ver',OLD,null,0],['new ua, page ver',NEW,null,0],['new ua 7.x',NEW,'7.20260901.00.00',0]])await one(...a).catch(e=>console.log(a[0],'ERR',e.message))})();
