"use strict";
const $=id=>document.getElementById(id);
let token="", epoch=0, state={}, commandBusy=false, errors=0, markTimer;
const pictures={frame:{image:$("live"),waiting:$("waiting"),size:$("dimensions"),seq:0,url:null,lastSeen:0},crop:{image:$("crop"),waiting:$("cropWaiting"),size:$("cropSize"),seq:0,url:null,lastSeen:0}};
function clearPicture(p,preserveSequence=false){if(p.url)URL.revokeObjectURL(p.url);p.url=null;if(!preserveSequence)p.seq=0;p.lastSeen=0;p.image.removeAttribute("src");p.image.hidden=true;p.waiting.hidden=false;p.size.textContent="";if(p===pictures.frame){$("guide").hidden=true;$("reticle").hidden=true;}}
function reset(message){epoch++;token="";state={};commandBusy=false;errors=0;Object.values(pictures).forEach(clearPicture);$("workspace").hidden=true;$("pair").hidden=false;$("code").value="";$("pairResult").textContent=message;$("connection").textContent="Not paired";}
async function request(path,options={},t=token){const ctrl=new AbortController();const timer=setTimeout(()=>ctrl.abort(),3000);try{return await fetch(path,{...options,cache:"no-store",headers:{Authorization:"Bearer "+t,...options.headers},signal:ctrl.signal});}finally{clearTimeout(timer)}}
function authError(r){return ({401:"Incorrect or expired pairing code.",403:"Another PC is paired or access denied.",410:"Sharing has expired.",429:"Too many invalid attempts. Restart sharing on the phone."})[r.status];}
function schedule(fn,ms,e){if(e===epoch&&token)setTimeout(()=>{if(e===epoch&&token)fn(e)},ms);}
function fail(e,error){if(e!==epoch)return;if(error&&error.auth){reset(error.message);return;}if(++errors>=3)reset("Connection lost. Check the phone and reconnect.");}
function check(r){const msg=authError(r);if(msg)throw Object.assign(new Error(msg),{auth:true});if(!r.ok)throw new Error("HTTP "+r.status);return r;}
$("pair").addEventListener("submit",async e=>{e.preventDefault();const t=$("code").value.trim().toUpperCase();const id=++epoch;$("pairResult").textContent="Connecting…";try{const r=check(await request("/api/state",{},t));const s=await r.json();if(id!==epoch)return;token=t;state=s;errors=0;$("pair").hidden=true;$("workspace").hidden=false;$("connection").textContent="Paired · local connection";$("code").value="";$("commandResult").textContent="";render();pollState(id);pollPicture("frame",id);pollPicture("crop",id);}catch(err){if(id===epoch)reset(err.auth?err.message:"Unable to reach phone. Check the network and displayed address.");}});
function render(){
 const ready=state.cameraReady===true;
 $("status").textContent=state.status||"Waiting for camera";
 $("details").textContent=state.details||"";
 $("focusState").textContent=(state.focusMode||"Waiting")+" · "+(state.focusStatus||"");
 $("scan").textContent=state.scanning?"Pause scan":"Start scan";
 document.querySelectorAll("[data-control]").forEach(el=>el.disabled=!ready||commandBusy);
 for(const id of ["mode","engine"]){if(state[id]&&document.activeElement!==$(id))$(id).value=state[id]}
 function range(id,value,min,max,enabled){const el=$(id);el.min=min;el.max=max;el.disabled=!ready||commandBusy||!enabled;if(document.activeElement!==el&&!el.matches(":active"))el.value=value}
 range("zoom",state.zoom??1,state.zoomMin??1,state.zoomMax??1,state.zoomMax>state.zoomMin);
 range("ev",state.ev??0,state.evMin??0,state.evMax??0,state.evMax>state.evMin);
 range("manual",state.manualFraction??.5,0,1,!!state.manualSupported);
 $("zoomValue").textContent=Number(state.zoom??1).toFixed(2)+"×";
 $("evValue").textContent=((state.ev??0)*(state.evStep??0)).toFixed(2)+" EV";
 $("manualValue").textContent=state.manualSupported?Math.round((state.manualFraction??.5)*100)+"% near":"Unavailable";
 $("torch").disabled=!ready||commandBusy||!state.torchSupported;$("torch").checked=!!state.torch;$("assist").checked=!!state.assist;
 for(const id of ["sharpness","brightness","contrast"])$(id).textContent=Number.isFinite(state[id])?Math.round(state[id]):"—";
 if(!state.scanning||["Portrait","Barcode"].includes(state.mode))clearPicture(pictures.crop);
 drawGuide();
}
function drawGuide(){const g=$("guide"),v=state.guide;if(pictures.frame.image.hidden||!Array.isArray(v)||v.length!==4||!v.every(Number.isFinite)){g.hidden=true;return;}g.hidden=false;g.style.left=v[0]*100+"%";g.style.top=v[1]*100+"%";g.style.width=v[2]*100+"%";g.style.height=v[3]*100+"%";g.classList.toggle("ready",!!state.guideReady);}
async function pollState(e){try{const r=check(await request("/api/state"));const s=await r.json();if(e!==epoch)return;state=s;errors=0;render();}catch(err){fail(e,err);}finally{schedule(pollState,300,e);}}
async function pollPicture(name,e){const p=pictures[name];try{const r=check(await request("/api/"+name+"?after="+p.seq));if(e!==epoch)return;if(r.status===204){if(r.headers.get("X-Frame-Cleared")==="1")clearPicture(p);else if(name==="frame"&&p.lastSeen&&Date.now()-p.lastSeen>4000){clearPicture(p,true);p.waiting.textContent="No new camera frames · check the phone";}}else{const b=await r.blob();if(e!==epoch)return;if(name==="crop"&&(!state.scanning||["Portrait","Barcode"].includes(state.mode)))return;const url=URL.createObjectURL(b);const previous=p.url;p.url=url;p.seq=Number(r.headers.get("X-Frame-Seq"))||0;p.lastSeen=Date.now();p.waiting.textContent=name==="frame"?"Waiting for camera frames…":"Available during MRZ recognition";p.image.src=url;p.image.hidden=false;p.waiting.hidden=true;p.size.textContent=(r.headers.get("X-Frame-Width")||"")+" × "+(r.headers.get("X-Frame-Height")||"");if(previous)URL.revokeObjectURL(previous);if(name==="frame")drawGuide();}}catch(err){if(e===epoch&&name==="frame"&&p.lastSeen&&Date.now()-p.lastSeen>4000){clearPicture(p,true);p.waiting.textContent="Camera connection interrupted";}fail(e,err);}finally{schedule(id=>pollPicture(name,id),name==="frame"?125:350,e);}}
async function command(raw){if(!token||commandBusy)return;const e=epoch;commandBusy=true;render();$("commandResult").textContent="Sending…";try{const r=await request("/api/control",{method:"POST",headers:{"Content-Type":"text/plain"},body:raw});if(e!==epoch)return;if(r.status===409){$("commandResult").textContent="Phone busy. Try again.";return;}check(r);$("commandResult").textContent="Request queued · check phone status.";}catch(err){if(e===epoch){$("commandResult").textContent="Request failed. Check connection.";fail(e,err);}}finally{if(e===epoch){commandBusy=false;render();}}}
$("disconnect").addEventListener("click",async()=>{if(commandBusy)return;await command("disconnect");reset("Disconnected. Stop sharing on the phone if it is still enabled.");});
for(const id of ["refocus","lock","auto","next"])$(id).addEventListener("click",()=>command(id));
$("scan").addEventListener("click",()=>command("scan,"+(state.scanning?"pause":"start")));
for(const id of ["mode","engine","zoom","ev","manual"])$(id).addEventListener("change",()=>command(id+","+$(id).value));
for(const id of ["torch","assist"])$(id).addEventListener("change",()=>command(id+","+($(id).checked?"on":"off")));
for(const id of ["zoom","ev","manual"])$(id).addEventListener("input",()=>{$(id+"Value").textContent=id==="zoom"?Number($(id).value).toFixed(2)+"×":id==="ev"?(Number($(id).value)*(state.evStep||0)).toFixed(2)+" EV":Math.round(Number($(id).value)*100)+"% near";});
$("camera").addEventListener("click",e=>{if($("live").hidden||!state.cameraReady||commandBusy)return;const r=$("live").getBoundingClientRect();const x=Math.max(0,Math.min(1,(e.clientX-r.left)/r.width)),y=Math.max(0,Math.min(1,(e.clientY-r.top)/r.height));$("reticle").style.left=x*100+"%";$("reticle").style.top=y*100+"%";$("reticle").hidden=false;clearTimeout(markTimer);markTimer=setTimeout(()=>$("reticle").hidden=true,1400);command("focus,"+x.toFixed(4)+","+y.toFixed(4));});
window.addEventListener("pagehide",()=>{epoch++;token="";Object.values(pictures).forEach(clearPicture);});
