/* Browser controller: requests JSON from Python, updates the UI and Cesium globe. */
const $ = id => document.getElementById(id);
const state = {
  group: "stations", catalog: [], meta: null, selected: null,
  reference: 0, time: 0, running: true, speed: 1, generation: 0,
  points: new Map(), markers: new Map(), lastOrbit: null, passSequence: 0, initialView: true,
  positionsBusy: false, orbitBusy: false
};
let viewer, orbitLine, groundLine, observer;
const fmt = (value, digits=1) => Number.isFinite(value) ? value.toFixed(digits) : "—";
const utc = value => new Date(value).toISOString().replace("T"," ").slice(0,19) + "Z";
const color = name => Cesium.Color.fromCssColorString(name);
const selectedColor = () => color("#ffac45");
const otherColor = () => color("#acb5c0");
const toCartesian = point => new Cesium.Cartesian3(...point.xyz.map(v=>v*1000));

async function api(path, parameters={}) {
  const response = await fetch("/api/" + path + "?" + new URLSearchParams(parameters));
  const result = await response.json();
  if (!response.ok) throw new Error(result.error || "Request failed");
  return result;
}
function params(extra={}) {
  return {group:state.group, id:state.selected, time:new Date(state.time).toISOString(), ...extra};
}

function initGlobe() {
  if (typeof Cesium === "undefined") {
    $("mapMessage").textContent="Cesium could not load. Check your internet connection; tracking tables still work.";
    return;
  }
  try {
    viewer = new Cesium.Viewer("globe", {
      baseLayer:false, animation:false, timeline:false, geocoder:false,
      homeButton:false, sceneModePicker:false, navigationHelpButton:false,
      baseLayerPicker:false, fullscreenButton:false, infoBox:false,
      requestRenderMode:true, maximumRenderTimeChange:Infinity,
      selectionIndicator:false, skyBox:false
    });
    viewer.scene.backgroundColor = color("#000000");
    viewer.scene.globe.baseColor = color("#17262c");
    viewer.scene.globe.enableLighting = false;
    viewer.scene.globe.showGroundAtmosphere = true;
    viewer.scene.screenSpaceCameraController.minimumZoomDistance=300000;
    viewer.scene.screenSpaceCameraController.maximumZoomDistance=100000000;
    viewer.scene.camera.setView({destination:Cesium.Cartesian3.fromDegrees(-98,23,12300000)});
    // Natural Earth raster tiles ship with Cesium; no ion access token is needed.
    Cesium.TileMapServiceImageryProvider.fromUrl(Cesium.buildModuleUrl("Assets/Textures/NaturalEarthII/"))
      .then(provider=>viewer.imageryLayers.addImageryProvider(provider))
      .catch(()=>{$("mapMessage").textContent="Earth imagery unavailable; orbital geometry is still displayed."});
    viewer.screenSpaceEventHandler.setInputAction(event=>{
      const picked = viewer.scene.pick(event.position);
      if (picked && picked.id && state.catalog.some(s=>s.id===picked.id.id)) selectSatellite(picked.id.id);
    }, Cesium.ScreenSpaceEventType.LEFT_CLICK);
    $("mapMessage").textContent="";
  } catch(error) {
    viewer=null;
    $("mapMessage").textContent="3D rendering unavailable. The satellite metrics and pass calculations still work.";
    console.error(error);
  }
}

function setStatus(meta) {
  const status=$("status");
  status.classList.toggle("warning",meta.mode!=="recent");
  status.replaceChildren(document.createElement("i"),document.createTextNode(
    meta.mode==="historical" ? "Historical replay" : meta.mode==="cached" ? "Cached orbital data" : "Recent orbital data"));
  $("sourceTime").textContent="Retrieved " + utc(meta.fetched_at);
  $("sourceMessage").textContent=meta.message;
  $("now").textContent=meta.mode==="historical" ? "Reset replay" : "Return to now";
}

function renderList() {
  const query=$("search").value.trim().toLowerCase();
  const matches=state.catalog.filter(s=>s.name.toLowerCase().includes(query)||s.id.includes(query));
  $("count").textContent=matches.length+"/"+state.catalog.length;
  const list=$("list"); list.replaceChildren();
  for(const s of matches) {
    const button=document.createElement("button");
    button.className="sat-row"+(s.id===state.selected?" active":"");
    button.setAttribute("aria-pressed",String(s.id===state.selected));
    const label=document.createElement("span");
    label.className="sat-label";label.textContent=s.name;
    const number=document.createElement("span");
    number.className="sat-number";number.textContent=s.id;
    button.append(label,number);button.addEventListener("click",()=>selectSatellite(s.id));list.append(button);
  }
  if(!matches.length) list.textContent="No matching satellites.";
}
function clearOrbit() {
  if(viewer) {
    if(orbitLine) viewer.entities.remove(orbitLine);
    if(groundLine) viewer.entities.remove(groundLine);
  }
  orbitLine=null;groundLine=null;state.lastOrbit=null;
}
function clearPasses(message="Calculate passes for this satellite.") {
  state.passSequence++;
  $("predict").disabled=false;
  const p=document.createElement("p");p.className="muted";p.textContent=message;
  $("passes").replaceChildren(p);
}
async function loadCatalog() {
  const generation=++state.generation;
  state.group=$("group").value;state.meta=null;state.catalog=[];state.selected=null;state.initialView=true;
  state.points.clear();state.markers.clear();clearOrbit();clearPasses();
  if(viewer) {viewer.entities.removeAll();observer=null;}
  $("status").textContent="Loading catalog…";
  $("satName").textContent="Loading satellites…";
  $("list").textContent="Retrieving orbital elements…";
  for(const id of ["altitude","velocity","inclination","period","latitude","longitude","epoch","satId"]) $(id).textContent="—";
  try {
    const data=await api("catalog",{group:state.group});
    if(generation!==state.generation) return;
    state.meta=data.meta;state.catalog=data.satellites;
    state.reference=Date.parse(data.meta.reference_time);state.time=state.reference;
    state.running=true; $("play").textContent="Ⅱ";$("speed").value="1";state.speed=1;
    $("search").value="";setStatus(state.meta);
    selectSatellite(state.catalog.find(s=>s.id==="25544")?.id || state.catalog[0]?.id);
    renderList();updateClock();await updatePositions();
  } catch(error) {
    if(generation!==state.generation) return;
    $("status").textContent="Data unavailable";
    $("list").textContent=error.message;
    $("satName").textContent="Catalog unavailable";
  }
}
function selectSatellite(id) {
  if(!id || !state.catalog.some(s=>s.id===id)) return;
  state.selected=id;clearOrbit();clearPasses();renderList();
  const satellite=state.catalog.find(s=>s.id===id);
  $("satName").textContent=satellite.name;
  $("satId").textContent="NORAD "+satellite.id;
  $("inclination").textContent=fmt(satellite.inclination,2)+"°";
  $("period").textContent=fmt(satellite.period,1);
  $("epoch").textContent=utc(satellite.epoch);
  updateDetails();updateMarkers();updateOrbit();predict();
}
function updateDetails() {
  const point=state.points.get(state.selected);
  $("altitude").textContent=fmt(point?.alt,1);
  $("velocity").textContent=fmt(point?.speed,2);
  $("latitude").textContent=point ? fmt(point.lat,3)+"°" : "—";
  $("longitude").textContent=point ? fmt(point.lon,3)+"°" : "—";
}
function updateMarkers() {
  if(!viewer) return;
  for(const [id,entity] of state.markers) {
    if(!state.points.has(id)) {viewer.entities.remove(entity);state.markers.delete(id);}
  }
  for(const point of state.points.values()) {
    const active=point.id===state.selected;
    const name=state.catalog.find(s=>s.id===point.id)?.name || point.id;
    let marker=state.markers.get(point.id);
    if(!marker) {
      marker=viewer.entities.add({
        id:point.id,position:toCartesian(point),
        point:{pixelSize:active?9:4,color:active?selectedColor():otherColor(),outlineColor:color("#111111"),outlineWidth:1.5},
        label:{text:name,font:"12px sans-serif",fillColor:Cesium.Color.WHITE,showBackground:true,backgroundColor:color("#202020"),pixelOffset:new Cesium.Cartesian2(12,-12),horizontalOrigin:Cesium.HorizontalOrigin.LEFT,show:active}
      });
      state.markers.set(point.id,marker);
    }else{
      marker.position=toCartesian(point);
      marker.point.pixelSize=active?9:4;
      marker.point.color=active?selectedColor():otherColor();
      marker.label.show=active;
    }
  }
}
async function updatePositions() {
  if(!state.meta||state.positionsBusy)return;
  state.positionsBusy=true;const generation=state.generation;
  try {
    const data=await api("positions",params());
    if(generation!==state.generation)return;
    if(data.meta.fetched_at!==state.meta.fetched_at){loadCatalog();return;}
    if(data.meta.mode!==state.meta.mode){
      if(data.meta.mode==="historical"){loadCatalog();return;}
      state.meta=data.meta;setStatus(state.meta);
    }
    state.points=new Map(data.positions.map(p=>[p.id,p]));
    updateMarkers();updateDetails();
    if(viewer&&state.initialView){
      const p=state.points.get(state.selected);
      if(p){viewer.camera.setView({destination:Cesium.Cartesian3.fromDegrees(p.lon,p.lat,Math.max(12300000,(p.alt+11000)*1000))});state.initialView=false;}
    }
    if(viewer)viewer.scene.requestRender();
    if(!state.lastOrbit || Math.abs(state.time-state.lastOrbit)>60000) updateOrbit();
  }catch(error){console.warn(error);if(generation===state.generation) $("sourceMessage").textContent=error.message;}
  finally{state.positionsBusy=false;}
}
async function updateOrbit() {
  if(!state.meta||!state.selected||state.orbitBusy)return;
  state.orbitBusy=true;const generation=state.generation,id=state.selected,time=state.time;
  try{
    const data=await api("orbit",params());
    if(generation!==state.generation||id!==state.selected)return;
    clearOrbit();
    if(viewer){
      orbitLine=viewer.entities.add({polyline:{positions:data.points.map(toCartesian),width:1.8,material:color("#eeeeee"),arcType:Cesium.ArcType.NONE}});
      groundLine=viewer.entities.add({polyline:{positions:data.points.map(p=>Cesium.Cartesian3.fromDegrees(p.lon,p.lat,10000)),width:1.2,material:new Cesium.PolylineDashMaterialProperty({color:color("#939393"),dashLength:10}),arcType:Cesium.ArcType.GEODESIC}});
    }
    state.lastOrbit=time;if(viewer)viewer.scene.requestRender();
  }catch(error){console.warn(error);if(generation===state.generation&&id===state.selected) $("sourceMessage").textContent=error.message;}
  finally{state.orbitBusy=false;}
}
function observerLocation() {
  const val=$("city").value;
  const fields=val==="custom"?[$("customLat").value,$("customLon").value]:val.split(",");
  if(fields.some(s=>s.trim()===""))throw Error("Enter both coordinates.");
  const [lat,lon]=fields.map(Number);
  if(!Number.isFinite(lat)||!Number.isFinite(lon)||Math.abs(lat)>90||Math.abs(lon)>180)throw Error("Enter latitude −90 to 90 and longitude −180 to 180.");
  return {lat,lon};
}
function showObserver(lat,lon) {
  if(!viewer)return;
  if(observer)viewer.entities.remove(observer);
  observer=viewer.entities.add({position:Cesium.Cartesian3.fromDegrees(lon,lat,2000),
    point:{pixelSize:8,color:color("#91b8df"),outlineColor:Cesium.Color.BLACK,outlineWidth:1},
    label:{text:"Observer",font:"11px sans-serif",fillColor:color("#91b8df"),pixelOffset:new Cesium.Cartesian2(9,12),horizontalOrigin:Cesium.HorizontalOrigin.LEFT}});
}
async function predict(){
  if(!state.selected||!state.meta)return;
  const sequence=++state.passSequence;
  $("predict").disabled=true;$("passes").textContent="Calculating geometric passes…";
  try{
    const {lat,lon}=observerLocation();showObserver(lat,lon);
    const data=await api("passes",params({lat,lon}));
    if(sequence!==state.passSequence)return;
    $("passes").replaceChildren();
    const note=document.createElement("div");note.className="pass-meta";
    note.textContent="24h from "+utc(data.time)+" · times shown in UTC";$("passes").append(note);
    if(!data.passes.length) {const p=document.createElement("p");p.className="muted";p.textContent="No passes above 10° in this window."; $("passes").append(p);}
    const list=document.createElement("div");list.className="pass-list";
    for(const p of data.passes){
      const row=document.createElement("div");row.className="pass-row";
      const rise=document.createElement("b");rise.textContent=(p.clipped_start?"In progress · ":"")+utc(p.rise).slice(5,16);
      const elev=document.createElement("span");elev.className="elevation";elev.textContent=fmt(p.max_elevation,1)+"°";
      const details=document.createElement("small");
      details.textContent="End "+utc(p.set).slice(5,16)+" · "+fmt(p.duration_seconds/60,1)+" min"+(p.clipped_end?" · window ends":"");
      row.append(rise,elev,details);list.append(row);
    }
    $("passes").append(list);
  }catch(error){if(sequence===state.passSequence)$("passes").textContent=error.message;}
  finally{if(sequence===state.passSequence)$("predict").disabled=false;}
}
function updateClock(){
  if(!state.meta)return;
  $("clock").textContent=utc(state.time);
  const minutes=Math.round((state.time-state.reference)/60000);
  $("timeSlider").value=String(minutes);
  $("offset").textContent=(minutes>=0?"+":"")+minutes+" min";
  $("timeMode").textContent=(state.meta.mode==="historical"?"Historical replay":state.speed===1&&Math.abs(state.time-Date.now())<5000?"Real-time clock":"Simulated time")+" · modeled positions";
  if(viewer)viewer.clock.currentTime=Cesium.JulianDate.fromDate(new Date(state.time));
}
function resetTime(){
  if(!state.meta)return;
  if(state.meta.mode!=="historical")state.reference=Date.now();
  state.time=state.reference;state.speed=1;state.running=true;$("speed").value="1";$("play").textContent="Ⅱ";
  clearOrbit();clearPasses("Time changed. Recalculate passes for this window.");updateClock();updatePositions();predict();
}
$("group").addEventListener("change",loadCatalog);
$("search").addEventListener("input",renderList);
$("play").addEventListener("click",()=>{state.running=!state.running;$("play").textContent=state.running?"Ⅱ":"▶";$("play").setAttribute("aria-label",state.running?"Pause simulation":"Play simulation");});
$("speed").addEventListener("change",()=>state.speed=Number($("speed").value));
$("now").addEventListener("click",resetTime);
$("timeSlider").addEventListener("input",()=>{
  if(!state.meta)return;
  state.running=false;$("play").textContent="▶";state.time=state.reference+Number($("timeSlider").value)*60000;
  clearOrbit();clearPasses("Time changed. Recalculate passes for this window.");updateClock();
});
$("timeSlider").addEventListener("change",()=>{updatePositions();updateOrbit();predict();});
$("city").addEventListener("change",()=>{$("custom").hidden=$("city").value!=="custom";clearPasses("Observer changed. Calculate a new forecast.");if($("city").value!=="custom")predict();});
for(const id of ["customLat","customLon"])$(id).addEventListener("input",()=>clearPasses("Coordinates changed. Calculate a new forecast."));
$("predict").addEventListener("click",predict);
$("focus").addEventListener("click",()=>{
  const p=state.points.get(state.selected);if(viewer&&p)viewer.camera.flyTo({destination:Cesium.Cartesian3.fromDegrees(p.lon,p.lat,Math.max(2500000,(p.alt+1500)*1000)),duration:1.5});
});
$("resetView").addEventListener("click",()=>{if(viewer)viewer.camera.flyTo({destination:Cesium.Cartesian3.fromDegrees(-98,23,12300000),duration:1.5});});
initGlobe();loadCatalog();
let lastTick=performance.now();
setInterval(()=>{
  const now=performance.now(),elapsed=now-lastTick;lastTick=now;
  if(state.meta&&state.running){
    state.time+=elapsed*state.speed;
    if(state.time>=state.reference+86400000){state.time=state.reference+86400000;state.running=false;$("play").textContent="▶";}
  }
  updateClock();updatePositions();
},1000);
