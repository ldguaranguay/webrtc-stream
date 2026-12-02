/* Señal para Android: adapta la misma interfaz web al teléfono y añade la capturadora USB como una cámara más. */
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

var md=navigator.mediaDevices;if(!md||!md.getUserMedia)return;
var UVC='senal-usb-capture';
var oEnum=md.enumerateDevices.bind(md),oGum=md.getUserMedia.bind(md);
function info(){try{return JSON.parse(N.uvcInfo())}catch(e){return{present:false}}}
function dev(id,kind,label,group){return{deviceId:id,kind:kind,label:label,groupId:group||'',toJSON:function(){return{deviceId:id,kind:kind,label:label,groupId:group||''}}}}

/* Nombres claros para las cámaras del teléfono ("camera2 0, facing back" → "Trasera") */
function relabel(list){
 var out=list.map(function(d){
  var l=d.label||'',m=/camera2?\s*(\d+)\s*,\s*facing\s*(\w+)/i.exec(l);
  if(m){var f=m[2].toLowerCase();l=f==='back'?'Trasera':f==='front'?'Frontal':'Cámara externa'}
  return dev(d.deviceId,d.kind,l,d.groupId);
 });
 var seen={};out.forEach(function(d){if(d.kind==='videoinput'&&d.label){seen[d.label]=(seen[d.label]||0)+1;if(seen[d.label]>1)d.label=d.label+' '+seen[d.label]}});
 return out;
}

md.enumerateDevices=function(){
 return oEnum().catch(function(){return[]}).then(function(list){
  var out=relabel(list),i=info();
  if(i.present){
   var named=out.some(function(d){return d.kind==='videoinput'&&d.label});
   out.push(dev(UVC,'videoinput',named?'Capturadora '+(i.name||'USB'):'','senal-usb'));
  }
  return out;
 });
};

/* El sistema avisa cuando se conecta o desconecta una capturadora */
window.__senalDevChange=function(){try{md.dispatchEvent(new Event('devicechange'))}catch(e){}};

function wantId(v){if(!v||typeof v!=='object')return null;var d=v.deviceId;if(!d)return null;if(typeof d==='string')return d;if(Array.isArray(d))return d[0];return d.exact||d.ideal||null}
function num(x,d){if(typeof x==='number')return x;if(x&&typeof x==='object')return x.ideal||x.exact||x.max||x.min||d;return d}
function err(name,msg){var e;try{e=new DOMException(msg,name)}catch(_){e=new Error(msg);e.name=name}return e}

md.getUserMedia=function(c){
 c=c||{};
 if(wantId(c.video)!==UVC)return oGum(c);
 var v=c.video;
 var aud=c.audio?oGum({audio:c.audio,video:false}):Promise.resolve(null);
 return aud.then(function(as){
  return openUvc(num(v.width,1920),num(v.height,1080),num(v.frameRate,30)).then(function(track){
   var ms=new MediaStream([track]);if(as)as.getAudioTracks().forEach(function(t){ms.addTrack(t)});return ms;
  },function(e){if(as)as.getTracks().forEach(function(t){t.stop()});throw e});
 });
};

/* Capturadora USB → canvas → pista de video normal que va por WebRTC */
var users=0;
function openUvc(w,h,fps){
 var why='';try{why=N.uvcStart(w|0,h|0,fps|0)}catch(e){why='La capturadora USB no está disponible'}
 if(why)return Promise.reject(err('NotFoundError',why));
 users++;
 var canvas=document.createElement('canvas');canvas.width=w>0?w:1920;canvas.height=h>0?h:1080;
 var ctx=canvas.getContext('2d',{alpha:false,desynchronized:true});
 ctx.fillStyle='#000';ctx.fillRect(0,0,canvas.width,canvas.height);
 var cs=canvas.captureStream(0),track=cs.getVideoTracks()[0];
 var st={ended:false,released:false,seq:0,drawn:0,frames:0,t0:performance.now(),rate:fps};
 var oStop=track.stop.bind(track);
 function release(){if(st.released)return;st.released=true;users=Math.max(0,users-1);if(!users){try{N.uvcStop()}catch(e){}}}
 track.stop=function(){if(st.ended)return;st.ended=true;oStop();release()};
 track.getSettings=function(){return{deviceId:UVC,groupId:'senal-usb',width:canvas.width,height:canvas.height,frameRate:Math.round(st.rate)||fps,aspectRatio:canvas.width/canvas.height,resizeMode:'none'}};
 try{Object.defineProperty(track,'label',{configurable:true,get:function(){return 'Capturadora USB'}})}catch(e){}
 function draw(bmp,s){
  if(st.ended||s<=st.drawn){bmp.close&&bmp.close();return}
  st.drawn=s;
  if(canvas.width!==bmp.width||canvas.height!==bmp.height){canvas.width=bmp.width;canvas.height=bmp.height}
  ctx.drawImage(bmp,0,0);bmp.close&&bmp.close();
  if(track.requestFrame)track.requestFrame();
  st.frames++;var now=performance.now();if(now-st.t0>=2000){st.rate=st.frames*1000/(now-st.t0);st.frames=0;st.t0=now}
 }
 return new Promise(function(resolve,reject){
  var first=true;
  var timer=setTimeout(function(){if(first)fail(err('NotReadableError','La capturadora no envía imagen. Revisa el cable y la fuente HDMI'))},20000);
  function fail(e){clearTimeout(timer);if(!st.ended){st.ended=true;oStop();release()}reject(e)}
  function ended(){if(st.ended)return;st.ended=true;oStop();release();try{track.dispatchEvent(new Event('ended'))}catch(e){}}
  function loop(){
   if(st.ended)return;
   fetch('/__uvc/frame?after='+st.seq,{cache:'no-store'}).then(function(r){
    if(st.ended)return;
    if(r.status===204){loop();return}
    if(r.status!==200)return r.text().then(function(t){throw err('NotReadableError',t||'La capturadora se detuvo')});
    var s=+r.headers.get('X-Seq')||st.seq+1;if(s>st.seq)st.seq=s;
    return r.blob().then(function(b){
     loop();
     return createImageBitmap(b).then(function(bmp){
      draw(bmp,s);
      if(first){first=false;clearTimeout(timer);resolve(track)}
     },function(){});
    });
   }).catch(function(e){if(first)fail(e);else ended()});
  }
  loop();
 });
}
})();
