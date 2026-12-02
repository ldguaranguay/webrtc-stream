/* Señal para Android: adapta la misma interfaz web al teléfono.
   - Todas las cámaras: nombres claros y lentes extra (gran angular, teleobjetivo) abiertas por el teléfono.
   - Capturadora USB como una cámara más.
   - Estabilidad: una sola apertura de cámara a la vez, reutiliza la cámara al cambiar de micrófono,
     reintenta si Android tarda en soltarla y la reinicia sola si la imagen se congela.
   - Pantalla completa: solo la imagen. */
(function(){
'use strict';
var N=window.SenalNative;if(!N||window.__senalAndroid)return;window.__senalAndroid=true;
try{window.SENAL_VER_BASE=N.viewerBase()}catch(e){}

/* Es una app: nada de service worker, y se comporta como "pantalla de inicio" */
try{Object.defineProperty(navigator,'serviceWorker',{configurable:true,get:function(){return{register:function(){return Promise.resolve()}}}})}catch(e){}
try{Object.defineProperty(navigator,'standalone',{configurable:true,get:function(){return true}})}catch(e){}
var mm=window.matchMedia&&window.matchMedia.bind(window);
if(mm)window.matchMedia=function(q){var r=mm(q);if(/display-mode\s*:\s*standalone/.test(String(q))){try{Object.defineProperty(r,'matches',{configurable:true,value:true})}catch(e){}}return r};

/* Copiar y compartir con el sistema */
try{
 var clip=navigator.clipboard||{};
 clip.writeText=function(t){N.copy(String(t));return Promise.resolve()};
 if(!navigator.clipboard)Object.defineProperty(navigator,'clipboard',{configurable:true,value:clip});
}catch(e){}
navigator.share=function(d){N.share(String((d&&(d.url||d.text))||''));return Promise.resolve()};

/* Pantalla completa = solo la imagen. Para salir: gesto atrás o doble toque */
function addStyle(){
 var st=document.createElement('style');
 st.textContent='#stage:fullscreen>:not(video),#stage:-webkit-full-screen>:not(video),#stage:fullscreen .hud,#stage:fullscreen .ctrls{display:none!important}'+
  '.stage:fullscreen,.stage:-webkit-full-screen{background:#000!important;border:0!important;border-radius:0!important}'+
  '.stage:fullscreen video,.stage:-webkit-full-screen video{position:absolute!important;inset:0!important;width:100%!important;height:100%!important;object-fit:contain!important;opacity:1!important}';
 document.head.appendChild(st);
 document.addEventListener('dblclick',function(){if(document.fullscreenElement)document.exitFullscreen().catch(function(){})},true);
}
if(document.head)addStyle();else document.addEventListener('DOMContentLoaded',addStyle);

var md=navigator.mediaDevices;if(!md||!md.getUserMedia)return;
var UVC='senal-usb-capture',CAM='senal-cam:';
var oEnum=md.enumerateDevices.bind(md),oGum=md.getUserMedia.bind(md);
function J(f,d){try{return JSON.parse(f())}catch(e){return d}}
var catalog=null;
function getCatalog(){if(!catalog)catalog=J(function(){return N.cameraCatalog()},{system:{},extra:[],ids:[]});return catalog}
function dev(id,kind,label,group){return{deviceId:id,kind:kind,label:label,groupId:group||'',toJSON:function(){return{deviceId:id,kind:kind,label:label,groupId:group||''}}}}

function relabel(list){
 var cat=getCatalog();
 var out=list.map(function(d){
  var l=d.label||'',m=/camera2?\s*(\d+)\s*,\s*facing\s*(\w+)/i.exec(l);
  if(m){
   var n=cat.system[m[1]]||(cat.ids&&cat.system[cat.ids[+m[1]]]);
   if(n)l=n;else{var f=m[2].toLowerCase();l=f==='back'?'Trasera':f==='front'?'Frontal':'Cámara externa'}
  }
  return dev(d.deviceId,d.kind,l,d.groupId);
 });
 var seen={};out.forEach(function(d){if(d.kind==='videoinput'&&d.label){seen[d.label]=(seen[d.label]||0)+1;if(seen[d.label]>1)d.label=d.label+' '+seen[d.label]}});
 return out;
}

md.enumerateDevices=function(){
 return oEnum().catch(function(){return[]}).then(function(list){
  var out=relabel(list),named=out.some(function(d){return d.kind==='videoinput'&&d.label});
  /* lentes extra justo después de las cámaras del teléfono */
  var extra=(getCatalog().extra||[]).map(function(x){return dev(CAM+x.spec,'videoinput',named?x.label:'','senal-cam')});
  var lastCam=-1;out.forEach(function(d,i){if(d.kind==='videoinput')lastCam=i});
  if(extra.length)out.splice(lastCam+1,0,...extra);
  var u=J(function(){return N.uvcInfo()},{present:false});
  if(u.present)out.push(dev(UVC,'videoinput',named?'Capturadora '+(u.name||'USB'):'','senal-usb'));
  return out;
 });
};

window.__senalDevChange=function(){catalog=null;try{md.dispatchEvent(new Event('devicechange'))}catch(e){}};

function wantId(v){if(!v||typeof v!=='object')return null;var d=v.deviceId;if(!d)return null;if(typeof d==='string')return d;if(Array.isArray(d))return d[0];return d.exact||d.ideal||null}
function num(x,d){if(typeof x==='number')return x;if(x&&typeof x==='object')return x.ideal||x.exact||x.max||x.min||d;return d}
function err(name,msg){var e;try{e=new DOMException(msg,name)}catch(_){e=new Error(msg);e.name=name}return e}
var wait=function(ms){return new Promise(function(r){setTimeout(r,ms)})};

/* ===== Fuente de video única: se abre una vez y la página recibe copias (clones) ===== */
var src=null;
function closeSrc(s,fireEnded){
 if(!s||s.closed)return;s.closed=true;
 if(src===s)src=null;
 if(s.native){s.native.ended=true;try{N.nativeStop()}catch(e){}}
 var cl=s.clones.slice();
 try{s.base.stop()}catch(e){}
 cl.forEach(function(t){if(t.readyState!=='ended'){try{t.__senalStop()}catch(e){}if(fireEnded){try{t.dispatchEvent(new Event('ended'))}catch(e){}}}});
}
function hand(s){
 var t=s.base.clone();s.clones.push(t);
 var oStop=t.stop.bind(t);
 t.__senalStop=oStop;
 t.stop=function(){if(t.__done)return;t.__done=true;oStop();s.clones=s.clones.filter(function(x){return x!==t});if(!s.clones.length)setTimeout(function(){if(!s.clones.length)closeSrc(s,false)},400)};
 if(s.native){
  var n=s.native;
  t.getSettings=function(){return{deviceId:s.id,groupId:'senal',width:n.canvas.width,height:n.canvas.height,frameRate:Math.round(n.rate)||n.fps,aspectRatio:n.canvas.width/n.canvas.height,resizeMode:'none'}};
 }
 return t;
}

/* Abre una cámara del sistema; si Android aún no la soltó, reintenta */
function openSystem(v){
 var tries=0;
 function go(){
  return oGum({video:v,audio:false}).catch(function(e){
   tries++;
   if(tries<4&&e&&e.name!=='NotAllowedError'&&e.name!=='OverconstrainedError'&&e.name!=='NotFoundError')return wait(350*tries).then(go);
   throw e;
  });
 }
 return go().then(function(ms){return ms.getVideoTracks()[0]});
}

/* Fuente nativa (capturadora USB o lente extra) → canvas → pista de video */
function openNative(spec,w,h,fps){
 var why='';try{why=N.nativeStart(spec,w|0,h|0,fps|0)}catch(e){why='Esa cámara no está disponible'}
 if(why)return Promise.reject(err('NotFoundError',why));
 var canvas=document.createElement('canvas');canvas.width=w>0?w:1920;canvas.height=h>0?h:1080;
 var ctx=canvas.getContext('2d',{alpha:false,desynchronized:true});
 ctx.fillStyle='#000';ctx.fillRect(0,0,canvas.width,canvas.height);
 var base=canvas.captureStream().getVideoTracks()[0];
 var n={canvas:canvas,fps:fps,rate:fps,ended:false,seq:0,drawn:0,frames:0,t0:performance.now(),onFail:null};
 function draw(bmp,s,rot){
  if(n.ended||s<=n.drawn){bmp.close&&bmp.close();return}
  n.drawn=s;
  var sw=(rot===90||rot===270),W=sw?bmp.height:bmp.width,H=sw?bmp.width:bmp.height;
  if(canvas.width!==W||canvas.height!==H){canvas.width=W;canvas.height=H}
  if(rot){ctx.save();ctx.translate(W/2,H/2);ctx.rotate(rot*Math.PI/180);ctx.drawImage(bmp,-bmp.width/2,-bmp.height/2);ctx.restore()}
  else ctx.drawImage(bmp,0,0);
  bmp.close&&bmp.close();
  n.frames++;var now=performance.now();if(now-n.t0>=2000){n.rate=n.frames*1000/(now-n.t0);n.frames=0;n.t0=now}
 }
 return new Promise(function(resolve,reject){
  var first=true;
  var timer=setTimeout(function(){if(first)fail(err('NotReadableError',spec==='uvc'?'La capturadora no envía imagen. Revisa el cable y la fuente HDMI':'Esa lente no envía imagen'))},spec==='uvc'?20000:8000);
  function fail(e){clearTimeout(timer);if(!n.ended){n.ended=true;try{base.stop()}catch(_){}try{N.nativeStop()}catch(_){}}reject(e)}
  function loop(){
   if(n.ended)return;
   fetch('/__uvc/frame?after='+n.seq,{cache:'no-store'}).then(function(r){
    if(n.ended)return;
    if(r.status===204){loop();return}
    if(r.status!==200)return r.text().then(function(t){throw err('NotReadableError',t||'La cámara se detuvo')});
    var s=+r.headers.get('X-Seq')||n.seq+1,rot=+r.headers.get('X-Rot')||0;if(s>n.seq)n.seq=s;
    return r.blob().then(function(b){
     loop();
     return createImageBitmap(b).then(function(bmp){
      draw(bmp,s,rot);
      if(first){first=false;clearTimeout(timer);resolve({base:base,native:n})}
     },function(){});
    });
   }).catch(function(e){if(first)fail(e);else if(!n.ended&&n.onFail)n.onFail(e)});
  }
  loop();
 });
}

md.getUserMedia=function(c){
 c=c||{};
 var v=c.video;
 if(!v)return oGum(c);
 var id=wantId(v),w=num(v.width,1920),h=num(v.height,1080),fps=num(v.frameRate,30);
 var spec=id===UVC?'uvc':(id&&id.indexOf(CAM)===0?id.slice(CAM.length):null);
 var key=(id||('facing:'+JSON.stringify(v.facingMode||'')))+'@'+w+'x'+h+'@'+fps;
 var aud=c.audio?oGum({audio:c.audio,video:false}):Promise.resolve(null);
 return aud.then(function(as){
  var p;
  if(src&&!src.closed&&src.key===key&&src.base.readyState==='live'){
   p=Promise.resolve(src);                     /* misma cámara (p. ej. solo cambió el micrófono): no se reabre */
  }else{
   closeSrc(src,false);                        /* Android no abre dos cámaras a la vez: suelta la anterior primero */
   var s={key:key,id:id,clones:[],closed:false,native:null,base:null};
   src=s;
   p=(spec?openNative(spec,w,h,fps).then(function(r){s.native=r.native;r.native.onFail=function(){recover(s)};return r.base}):wait(120).then(function(){return openSystem(v)}))
    .then(function(base){
     s.base=base;
     if(src!==s||s.closed){try{base.stop()}catch(e){}throw err('AbortError','Cambio de cámara')}
     base.addEventListener('ended',function(){if(!s.closed)recover(s)});
     return s;
    },function(e){if(src===s)src=null;s.closed=true;throw e});
  }
  return p.then(function(s){
   var ms=new MediaStream([hand(s)]);if(as)as.getAudioTracks().forEach(function(t){ms.addTrack(t)});return ms;
  },function(e){if(as)as.getTracks().forEach(function(t){t.stop()});throw e});
 });
};

/* ===== Vigilante: si la imagen se congela, se reinicia la cámara sola ===== */
var lastFrame=performance.now(),lastRecover=0,recent=[],tvf=-1;
function recover(s){
 if(!s||s.closed)return;
 var now=performance.now();
 if(now-lastRecover<4000)return;
 recent=recent.filter(function(t){return now-t<60000});
 if(recent.length>=4)return;          /* no entrar en bucle si la cámara de verdad no responde */
 lastRecover=now;recent.push(now);
 closeSrc(s,true);   /* la página recibe "ended" y vuelve a abrir la misma cámara */
}
function watchVideo(){
 var vid=document.getElementById('video');
 if(!vid||!vid.requestVideoFrameCallback){setTimeout(watchVideo,1000);return}
 var cb=function(){lastFrame=performance.now();vid.requestVideoFrameCallback(cb)};
 vid.requestVideoFrameCallback(cb);
 setInterval(function(){
  var s=src;
  if(!s||s.closed||!s.base||document.visibilityState!=='visible')return;
  var tr=vid.srcObject&&vid.srcObject.getVideoTracks&&vid.srcObject.getVideoTracks()[0];
  if(!tr||tr.readyState!=='live'||s.clones.indexOf(tr)<0)return;
  if(vid.paused){vid.play().catch(function(){});return}
  try{var q=vid.getVideoPlaybackQuality&&vid.getVideoPlaybackQuality().totalVideoFrames;if(q&&q!==tvf){tvf=q;lastFrame=performance.now()}}catch(e){}
  if(performance.now()-lastFrame>3500)recover(s);
 },1000);
 vid.addEventListener('emptied',function(){lastFrame=performance.now()});
 vid.addEventListener('loadeddata',function(){lastFrame=performance.now()});
}
if(document.readyState==='loading')document.addEventListener('DOMContentLoaded',watchVideo);else watchVideo();
document.addEventListener('visibilitychange',function(){lastFrame=performance.now()});
})();
