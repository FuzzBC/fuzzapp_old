// Box coordinates in mm: X right, Y back, Z up. Origin = inner front left corner of the box floor.
{
const $=i=>document.getElementById(i);
const RED='#d81e2c',YEL='#e39a00',BLK='#23262e',VIO='#8b3fc7';
// ---------- wiring geometry ----------
const clip=(n,k)=>[138.5,42.9+33*n+4.7*k];              // n: 0 +12V, 1 GND, 2 GND, 3 +5V; k: -2..2
// clips stand with the wire holes down: the wire comes down in front of them, runs under the holder and goes up into the clip
const intoClip=(n,k)=>{const[x,y]=clip(n,k);return[[121,y,20],[121.8,y,11],[125.5,y,7],[133,y,6.6],[137.4,y,9],[x,y,13],[x,y,22]]};
const back=(xc,x,d)=>[[xc,146,17],[xc,146,25],[xc,145.5,33],[x,151,38+d/4],[x,158,35+d/2],[x,169,35+d/2],[x,201,35+d/2]];
// 12 V feed of a strip: over everything along the clip wall, down into the +12V clip
const led12=(x,j,k)=>[[x-1.4,157,38],[x-1.4,152,41],[x+(118-x)*.6,146,43+1.5*j],[117+3*j,134,44],[117+3*j,90,44],[118,62,44],[119.5,clip(0,k)[1]+3,38],...intoClip(0,k)];
const j1=(i,n,k,z)=>{const x=85.8+(i-1.5)*5.08;return[[x,74,12],[x,68.6,12],[x+2,65.8,z],[100,66.2,z],[108,66,z+1],[116,clip(n,k)[1]+(n?-6:4),[0,13,23,32][i]],...intoClip(n,k)]};
const led=(x,k)=>[[[x-1.4,157,38],[x-1.4,152,40],[x+(124-x)*.6,147-k*2,38],[118,clip(3,k)[1],33],...intoClip(3,k)],
 [[x+1.4,157,38],[x+1.4,153,36],[x+(111.5+2.8*k-x)*.7,143-k*2,33],[111.5+2.8*k,clip(2,k-1)[1]+3,31],...intoClip(2,k-1)]];
// sensor INA219: header pin i on the module, along the floor beside the clips, over the board to its solder pad
const sig=(i,x,y)=>[[122+2.54*i,15.2,12],[122+2.54*i,18.5,11],[121.4+1.9*i,23,6],[120.2+1.6*i,28,3.4],[120.2+1.6*i,34,3],[120.2+1.6*i,66,3],[116+1.6*i,74,i>2?7:4],[109.5+1.6*i,82+1.6*i,20],[102+1.2*i,95+2.4*i,24],[x+7,y+(i>1?0:1.7*i),23],[x,y,17],[x,y,7]];
const ARD=[['A3','A3',0,58.42,1,'#cfd4de'],['A1','A1',1,53.34,1,'#8a5a2b'],['D8','D8',2,41.656,0,'#19b5a5'],['D4','D4',3,53.34,0,'#8c93a3'],
 ['SCL','SCL',4,18.796,0,'#2a6df0'],['SDA','SDA',5,21.336,0,'#f4f5f8'],['D11','D11',6,34.036,0,'#2aa7d8'],['D10','D10',7,36.576,0,'#2c9b4b'],
 ['D7','D7',8,45.72,0,'#7bc043'],['3V3','3.3V',13,35.56,1,VIO],['5V','5V',14,38.1,1,YEL],['GND','GND',15,40.64,1,BLK]];
const table=(h,r)=>'<table><tr>'+h.map(x=>`<th>${x}</th>`).join('')+'</tr>'+r.map(a=>'<tr>'+a.map(x=>`<td>${x}</td>`).join('')+'</tr>').join('')+'</table>';
const pins=r=>table(['Pin','Fir'],r);
// w: wires [points, colour, radius]; at: label point; plug: [x, width]
const B='Ies prin spate',F='Intră prin față și prin stânga',I='În interior';
const items=[
{id:'tv',g:B,name:'TV',sub:'mufă cu 2 pini (JST PA)',c:'#b3246e',at:[12.9,182,37],plug:[12.1,6,4.6],w:[[back(12.1,12.9,4),'#b3246e',2]],
 d:'<p>Cablul care îi spune Arduino-ului dacă televizorul e pornit. Iese prin prima fantă din spate.</p>'+pins([['1','semnal, A3 (maximum 5 V)'],['2','GND']])+'<p style="margin-top:8px">Înainte să-l conectezi, pe placă trebuie lipite RS1 = 2,2 kΩ (cu puntea JS1 de pe spate tăiată) și RP1 = 2 kΩ (cu JP1 spre −).</p>'},
{id:'lum',g:B,name:'Lumină',sub:'mufă cu 2 pini (JST XA)',c:'#6b7a00',at:[23.3,182,37],plug:[23.3,7.4,5.6],w:[[back(23.3,23.3,4),'#6b7a00',2]],
 d:'<p>Senzorul de lumină, în afara cutiei.</p>'+pins([['1','3,3 V'],['2','semnal, A1']])+'<p style="margin-top:8px">Pinul G de pe senzor ia GND prin cablul COM + BME, deci nu are fir separat. Rezistența e pe modul, deci RP2 rămâne gol.</p>'},
{id:'bed',g:B,name:'PIR BED',sub:'mufă cu 4 pini (JST XA)',c:'#0a7d62',at:[35.7,182,37.5],plug:[35.7,12.4,5.6],w:[[back(35.7,35.7,5),'#0a7d62',2.5]],
 d:'<p>Senzorul de mișcare de la pat. Merge la 5 V, deci pinul 4 rămâne gol.</p>'+pins([['1','5 V'],['2','GND'],['3','semnal, D8'],['4','gol']])},
{id:'com',g:B,name:'COM + BME',sub:'mufă cu 5 pini (JST XA)',c:'#5a3fc0',at:[51.5,182,38],plug:[51.5,14.9,5.6],w:[[back(51.5,51.5,6),'#5a3fc0',3]],
 d:'<p>Senzorul de mișcare COM și senzorul de temperatură și umiditate BME280, pe același cablu.</p>'+pins([['1','5 V'],['2','GND'],['3','mișcare, D4'],['4','SCL'],['5','SDA']])},
{id:'ledd',g:B,name:'LED semnal',sub:'mufă cu 3 pini (JST XA)',c:'#0b63b8',at:[67,182,37.5],plug:[67,9.9,5.6],w:[[back(67,67,5),'#0b63b8',2.5]],
 d:'<p>O singură mufă pentru toate cele 3 benzi, numai fire de semnal. Afară, fiecare fir merge la banda lui.</p>'+pins([['1','BED LAMP, D11 (bandă de 12 V)'],['2','TV COM, D10 (bandă de 12 V)'],['3','HeartBeat, D7 (bandă de 5 V)']])},
{id:'led5',g:B,name:'Alimentare LED, 3 cabluri',sub:'benzile de 12 V și HeartBeat la 5 V',c:'#a35c00',at:[102.9,182,38],w:[...[78.5,102.9,113.4].map(x=>[[[x,156,38],[x,162,38],[x,169,38],[x,201,38]],'#3a3f4b',3]),[led12(78.5,0,1),RED,1.1],[led(78.5,0)[1],BLK,1.1],[led(102.9,1)[0],YEL,1.1],[led(102.9,1)[1],BLK,1.1],[led(113.4,2)[0],YEL,1.1],[led(113.4,2)[1],BLK,1.1]],
 d:'<p>Trei cabluri cu câte 2 fire, direct din cleme. Nu trec prin placă.</p>'+table(['Cablu, de lângă mufa de semnal spre colț','Plus','Minus'],[['TV COM + BED LAMP','+12V','GND 2'],['fantă liberă','',''],['HeartBeat, început','+5V','GND 2'],['HeartBeat, final','+5V','GND 2']])+'<p style="margin-top:8px"><strong>12 V nu are voie să ajungă la banda HeartBeat sau în clema +5V.</strong> Pune o etichetă pe fiecare cablu, pentru că pe cutie nu scrie nimic lângă fante.</p>'},
{id:'spare',g:B,name:'Loc liber',sub:'deschidere de 14 × 8 mm',c:'#5b6472',at:[127.4,169,39],w:[],
 d:'<p>Pentru cabluri viitoare spre cleme. Nu trece nimic pe aici acum. Liberă este și fanta dintre cablul de 12 V și HeartBeat.</p>'},
{id:'p12',g:F,name:'Intrare 12 V',sub:'prin fața cutiei',c:'#c43d00',at:[119.5,-20,40],w:[[[[119.5,-32,40],[119.5,-10,40],[119.5,2,40],[119.5,11,39.5]],'#3a3f4b',4],[[[118.8,10,41],[121,13,43.5],[125.5,17,43],[126.3,18.9,39],[126.3,18.9,31]],RED,1.5],[[[120.2,10,38],[122.6,20,37.5],[124.3,32,37],[124.3,56,34],[122.5,64,28],...intoClip(1,-2)],BLK,1.5]],
 d:'<p>Cablul de la sursa de 12 V. Intră prin fanta marcată „12V” și nu merge direct în placă.</p>'+table(['Fir','Merge la'],[['plus, alb cu mov','senzorul INA219, apoi clema +12V'],['minus','clema GND']])},
{id:'usb',g:F,name:'USB-C Arduino',sub:'prin peretele din stânga',c:'#127a9c',at:[-40,48.7,12],w:[[[[-15,48.7,11.2],[-30,48.7,11.2],[-45,48.7,10.5],[-65,48.7,9]],'#2b2f3a',3]],
 d:'<p>Se bagă din afară, direct în Arduino, pentru programare. Cablul iese drept din perete și îl scoți când nu îl folosești.</p><p>Mufa rotundă a Arduino-ului nu se folosește, deci nu are gaură în cutie.</p>'},
{id:'j1',g:I,name:'Alimentare placă',sub:'mufa verde cu 4 poli',c:'#2c7d3f',at:[85.8,72,20],w:[[j1(3,0,2,13.4),RED,1.5],[j1(2,1,1,10.3),BLK,1.5],[j1(1,3,-1,7.2),YEL,1.5]],
 d:'<p>Firele groase de la cleme la placă.</p>'+table(['Pol, de la stânga','Vine din'],[['3V3','liber'],['5V','clema +5V'],['GND','clema GND'],['12V','clema +12V']])+'<p style="margin-top:8px">Polul 3V3 rămâne liber, pentru că placa ia 3,3 V din Arduino. Jumperul JP14 stă pe „ARD”.</p>'},
{id:'conv',g:I,name:'Convertor 12 V → 5 V',sub:'pe 4 suporturi, prins cu 2 bride',c:'#00705a',at:[93.5,29.5,36],w:[[[[98,8,17],[98.5,2,21],[101,2,31],[104.3,6,38.4],[107,14,39],[112,23,38],[118.5,34,35],...intoClip(0,-1)],RED,1.3],[[[92,8,17],[92.5,2,21],[96.5,2,31],[100.8,6,38.4],[102,14,39],[108,28,38],[116,60,34],...intoClip(1,-1)],BLK,1.3],[[[93.5,50,20],[93.5,57,24],[105,73,27],[110.5,93,29],[117,113,22],[118,126,21],...intoClip(3,-2)],YEL,1.3]],
 d:'<p>Face 5 V din 12 V, 2–3 A. În model, intrarea e spre față și ieșirea spre spate; la al tău poate fi invers.</p>'+table(['Fir','Clemă'],[['intrare plus','+12V'],['minus','GND'],['ieșire 5 V','+5V']])},
{id:'ina',g:I,name:'Senzor INA219',sub:'măsoară tensiunea și curentul de 12 V',c:'#6d2fb0',at:[128.8,19,33],w:[[[[131.3,18.9,31],[131.3,19,37.5],[135,20.5,40],[139,22,37],[139,22,14],[139,22.8,6.5],[138.6,27,4.6],[138.5,31.5,7],[138.5,33.5,13],[138.5,33.5,22]],RED,1.5],
 [sig(0,30,99.8),'#2a6df0',.65],[sig(1,33.5,99.8),'#f4f5f8',.65],[[[127.1,15.2,12],[127.1,18.5,11],[125.2,23,6],[123.4,28,3.4],[123.4,34,3],[123.4,66,3],[123.4,106,3],[126,115.5,3.6],[131.5,118.3,4.6],[137.2,118.3,8.4],[138.5,118.3,13],[138.5,118.3,22]],BLK,.65],[sig(3,82.2,112.5),VIO,.65]],
 d:'<p>Tot plusul de 12 V trece prin el, cu tot cu benzile de 12 V, deci arată consumul întregii cutii. Măsoară până la 3,2 A. Intră de sus în suportul din colțul cutiei, în fața clemei +12V, până fac clic cele două limbi.</p>'+table(['Senzor','Merge la'],[['VIN+','plusul intrării de 12 V'],['VIN-','clema +12V'],['SCL','placă, FIR SCL'],['SDA','placă, FIR SDA'],['GND','clema GND 2'],['VCC','placă, LIPIRE FIRE 3V3 (nu 5V)']])+'<p style="margin-top:8px">Mărimea modulului și ordinea pinilor diferă de la un model la altul. Leagă după numele scrise pe el.</p>'},
{id:'clips',g:I,name:'Cleme cu pârghie',sub:'+12V, GND, GND, +5V',c:'#c25700',at:[134,92.4,33],w:[[[[138.5,85.3,22],[138.5,85.3,13],[138.2,86.6,7.6],[137,90,4.8],[137,94.8,4.8],[138.2,98.2,7.6],[138.5,99.5,13],[138.5,99.5,22]],BLK,1.5]],
 d:'<p>Toată alimentarea se împarte aici. Clemele stau cu găurile în jos și manetele spre mijloc. Pui întâi firele în clemă, tragi de fiecare, apoi apeși clema de sus în suport. Lasă firele cu câțiva centimetri mai lungi. Cele două cleme GND se leagă între ele cu un fir scurt, pe dedesubt.</p>'+table(['Clemă','Fire puse'],[['+12V','senzorul INA219 (VIN-), convertor, voltmetru, benzile TV COM + BED LAMP, placă'],['GND 1','intrare, convertor, voltmetru, placă, legătura cu GND 2'],['GND 2','legătura cu GND 1, TV COM + BED LAMP, HeartBeat început, HeartBeat final, senzorul INA219'],['+5V','convertor, placă, HeartBeat la ambele capete']])+'<p style="margin-top:8px">Fiecare fir are locul lui. Rămâne liber un loc la +5V.</p>'},
{id:'ard',g:I,name:'Placă ↔ Arduino',sub:'12 fire, unul câte unul',c:'#0a53a8',at:[45,66,14],w:ARD.map(a=>[BWIRES[a[0]],a[5],.75]),
 d:'<p>Din pinii Arduino în clemele cu șurub ale plăcii. SCL, SDA, D11, D10 și D7 merg direct. A1, A3, 3V3, 5V, GND, D4 și D8 trec pe sub Arduino, întinse pe podeaua cutiei, deci le așezi înainte să îl înșurubezi. Sub placa nouă nu trece niciun fir.</p><p>Vezi traseele în vederea „Fire sub Arduino”. Numele de pe placă e același cu cel de pe Arduino.</p>'+table(['Placă','Arduino','Pentru'],[['A3','A3','TV'],['A1','A1','lumină'],['D8','D8','PIR BED'],['D4','D4','mișcare COM'],['SCL','SCL','BME280'],['SDA','SDA','BME280'],['D11','D11','LED spate'],['D10','D10','LED față'],['D7','D7','HeartBeat'],['3V3','3.3V','senzori'],['5V','5V','alimentare Arduino'],['GND','GND','minus comun']])+'<p style="margin-top:8px">D5, D6, D9 și A2 sunt libere. <strong>Clema 12V rămâne goală:</strong> Arduino primește doar 5 V, niciodată ambele.</p>'},
{id:'met',g:I,name:'Voltmetru în capac',sub:'arată tensiunea de 12 V',c:'#4a5470',at:[72,83,56],lid:1,w:[],
 d:'<p>Stă în capac. Lasă firele destul de lungi ca să poți ridica capacul.</p>'+table(['Fir','Clemă'],[['plus','+12V'],['minus','GND']])}
];
items.forEach((o,i)=>o.n=i+1);
const by=Object.fromEntries(items.map(o=>[o.id,o]));
const views=[
{n:'Tot',p:[-165,-235,285],t:[62,78,22],s:items.map(o=>o.id),lift:62},
{n:'Ieșiri spate',p:[95,385,215],t:[62,135,22],s:['tv','lum','bed','com','ledd','led5','spare']},
{n:'Alimentări',p:[25,-95,225],t:[100,66,14],s:['p12','ina','j1','conv','clips','led5']},
{n:'Senzor INA219',p:[35,170,200],t:[100,40,20],s:['p12','ina','clips','conv']},
{n:'Fire sub Arduino',p:[42,-60,185],t:[42,44,6],s:['ard'],bare:1},
{n:'USB și Arduino',p:[-125,-95,215],t:[22,58,10],s:['usb','ard']},
{n:'De sus',p:[66,80.9,440],t:[66,81,10],s:items.filter(o=>o.id!='met').map(o=>o.id)},
{n:'Închisă',p:[-190,-210,215],t:[66,78,26],s:['tv','lum','bed','com','ledd','led5','spare','p12','usb','met'],shut:1}];
$('views').innerHTML=views.map((v,i)=>`<button id="v${i}" aria-pressed="false">${v.n}</button>`).join('');
$('list').innerHTML=[B,F,I].map(g=>`<h2>${g}</h2><ul>`+items.filter(o=>o.g==g).map(o=>`<li id="i-${o.id}"><button aria-expanded="false"><b class="n" style="background:${o.c};color:#fff">${o.n}</b><span>${o.name}<small>${o.sub}</small></span></button><div>${o.d}</div></li>`).join('')+'</ul>').join('')+
 '<p class="note">Cutia, placa, convertorul (50 × 30 × 30 mm) și pozițiile mufelor sunt la scară. Senzorul INA219, grosimea cablurilor și traseul firelor sunt estimate. </p><p class="note"><strong>Culorile firelor de alimentare în model:</strong> roșu 12 V, portocaliu 5 V, negru GND, violet 3,3 V.</p>';
$('tags').innerHTML=items.map(o=>`<button id="t-${o.id}"><b style="background:${o.c};color:#fff">${o.n}</b><span>${o.name}</span></button>`).join('');
$('wires').innerHTML=items.map(o=>`<g id="l-${o.id}"><polyline fill="none" stroke="${o.c}" stroke-width="2"/><circle r="4" fill="${o.c}" stroke="#fff" stroke-width="1.5"/></g>`).join('');

let sel=null,view=views[0],lift=0,dirty=true,go=null;
let scene,cam,ctl,ren,lidG,ghostM,redraw=()=>{};
const stage=$('stage');
const calm=matchMedia('(prefers-reduced-motion:reduce)').matches;

try{
 ren=new THREE.WebGLRenderer({antialias:true,alpha:true});
 ren.setPixelRatio(Math.min(devicePixelRatio,2)); ren.outputEncoding=THREE.sRGBEncoding;
 stage.prepend(ren.domElement);
 scene=new THREE.Scene(); cam=new THREE.PerspectiveCamera(32,1,5,3000); cam.up.set(0,0,1);
 ctl=new THREE.OrbitControls(cam,ren.domElement); ctl.enableDamping=!calm; ctl.minDistance=60; ctl.maxDistance=1100; ctl.addEventListener('change',()=>dirty=true); ctl.addEventListener('start',()=>go=null);
 scene.add(new THREE.HemisphereLight('#ffffff','#8d95ad',.75));
 const sun=new THREE.DirectionalLight('#ffffff',.6); sun.position.set(-120,-160,300); scene.add(sun);
 const s2=new THREE.DirectionalLight('#ffffff',.25); s2.position.set(200,300,120); scene.add(s2);
 const mat=(c,o={})=>new THREE.MeshLambertMaterial({color:new THREE.Color(c).convertSRGBToLinear(),side:THREE.DoubleSide,...o});
 const bytes=s=>Uint8Array.from(atob(s),c=>c.charCodeAt(0)).buffer;
 lidG=new THREE.Group(); scene.add(lidG);
 const mesh=(k)=>{const m=MESH[k],v=Float32Array.from(new Int16Array(bytes(m.v)),x=>x/100),g=new THREE.BufferGeometry();
  g.setAttribute('position',new THREE.BufferAttribute(v,3)); g.setIndex(new THREE.BufferAttribute(m.w?new Uint32Array(bytes(m.f)):new Uint16Array(bytes(m.f)),1)); return g};
 const ardM=[]; window.setBare=v=>{ardM.forEach(m=>m.visible=!v);dirty=true};   // shows the wires under the Arduino
 for(const k in MESH){
  const g0=mesh(k),g=g0.toNonIndexed(); g.computeVertexNormals();
  const o=new THREE.Mesh(g,mat(new THREE.Color(...MESH[k].c))), inLid=/^(lid|battery|meter)/.test(k);
  (inLid?lidG:scene).add(o); const own=/^ina219/.test(k)?'ina':0;if(own){o.userData.id=own;(by[own].x=by[own].x||[]).push(o)} if(k=='base')ghostM=o;
  if(/^uno/.test(k))ardM.push(o);
  if(k=='lid'){o.material.transparent=true;o.material.opacity=.5;o.name='lid'}
  if(!/^pcb/.test(k)){const e=new THREE.LineSegments(new THREE.EdgesGeometry(g0,28),new THREE.LineBasicMaterial({color:'#2a3142',transparent:true,opacity:k=='base'?.45:.6}));(inLid?lidG:scene).add(e);if(/^uno/.test(k))ardM.push(e)}
 }
 const box=(x0,y0,z0,x1,y1,z1,c,m)=>{const o=new THREE.Mesh(new THREE.BoxGeometry(x1-x0,y1-y0,z1-z0),m||mat(c));o.position.set((x0+x1)/2,(y0+y1)/2,(z0+z1)/2);scene.add(o);return o};
 // board with its printed face
 const tx=new THREE.TextureLoader().load(BOARD_TOP,()=>dirty=true); tx.encoding=THREE.sRGBEncoding; tx.anisotropy=ren.capabilities.getMaxAnisotropy();
 const edge=mat('#1d3a2b'); box(5.5,82,5,105.5,152,6.6,0,[edge,edge,edge,edge,new THREE.MeshLambertMaterial({map:tx}),edge]);
 // Arduino details: USB-C, round jack, headers
 for(const q of [[2.4,44,9.6,10.4,53.4,13,'#c9ced8'],[1,13.2,9.6,14.7,22.4,20.8,'#1d2027'],[20.9,59.4,9.6,67.1,62.1,18.2,'#1d2027'],[29.9,11.2,9.6,67.1,13.9,18.2,'#1d2027'],[24,24,9.6,44,44,11.4,'#c9ced8'],[50,26,9.6,60,46,11.2,'#23262e']])ardM.push(box(...q));
 // wires
 const add=(o,p,c,r)=>{const m=new THREE.Mesh(new THREE.TubeGeometry(new THREE.CatmullRomCurve3(p.map(q=>new THREE.Vector3(...q)),false,'centripetal'),Math.max(40,p.length*12),r,10),mat(c));m.userData.id=o.id;o.m.push(m);scene.add(m);return m};
 const tag=(o,m)=>{m.userData.id=o.id;o.m.push(m);scene.add(m)};
 for(const o of items){o.m=[...(o.x||[])];o.w.forEach(w=>add(o,...w));
  if(o.plug){const[x,w,h]=o.plug;tag(o,box(x-w/2,146-h/2,12.5,x+w/2,146+h/2,20.5,'#f3f1e8'));}
 }
 tag(by.usb,box(-15,43,8.2,-2.6,54.4,14.2,'#2b2f3a')); tag(by.usb,box(-2.6,44.5,9.8,2.4,52.9,12.6,'#c9ced8'));
 const met=()=>{by.met.m.forEach(m=>{scene.remove(m);m.geometry.dispose()});by.met.m=[];const z=42.5+lift;
  add(by.met,[[87,81,z+2],[93,79,z-2],[108,62,Math.max(43.5,z*.7)],[117.5,47,43],...intoClip(0,0)],RED,.9);add(by.met,[[87,85,z+2],[93,85,z-3],[111,77,Math.max(37,z*.68)],[118,72,36],...intoClip(1,0)],BLK,.9);paint()};
 window.setLift=v=>{lift=v;lidG.position.z=v;met();dirty=true};
 const ray=new THREE.Raycaster();let dn;
 ren.domElement.addEventListener('pointerdown',e=>dn=[e.clientX,e.clientY]);
 ren.domElement.addEventListener('pointerup',e=>{if(!dn||Math.hypot(e.clientX-dn[0],e.clientY-dn[1])>5)return;const r=stage.getBoundingClientRect();
  ray.setFromCamera({x:(e.clientX-r.left)/r.width*2-1,y:1-(e.clientY-r.top)/r.height*2},cam);
  const h=ray.intersectObjects(items.flatMap(o=>o.m).filter(m=>m.visible))[0];pick(h?h.object.userData.id:null)});
 const size=()=>{const w=stage.clientWidth,h=stage.clientHeight;ren.setSize(w,h);cam.aspect=w/h;cam.updateProjectionMatrix();dirty=true};
 const ro=new ResizeObserver(()=>{size();if(go||!ro.moved)place(true);ro.moved=true});ro.observe(stage);
 const v3=new THREE.Vector3();
 redraw=()=>{const W=stage.clientWidth,H=stage.clientHeight,small=W<620,L=[],R=[];
  for(const o of items){const on=shown(o),t=$('t-'+o.id),l=$('l-'+o.id);t.style.display=on?'':'none';l.style.display=on&&!small?'':'none';if(!on)continue;
   v3.set(...o.at);if(o.lid)v3.z+=lift;v3.project(cam);const x=(v3.x+1)/2*W,y=(1-v3.y)/2*H;t.className=(small?'dot':'')+(sel==o.id?' on':'');
   if(small){t.style.transform=`translate(${x-12}px,${y-12}px)`;continue}
   (x<W/2?L:R).push({o,t,l,x,y,h:t.offsetHeight,w:t.offsetWidth})}
  for(const[a,left]of[[L,1],[R,0]]){const key=p=>p.y+.15*(left?p.x:W-p.x),end=H-(left?66:12);a.sort((p,q)=>key(p)-key(q));a.forEach(p=>p.ty=p.y-p.h/2);
   for(let n=0;n<150;n++){for(let i=1;i<a.length;i++){const p=a[i-1],q=a[i],d=p.ty+p.h+7-q.ty;if(d>0){p.ty-=d/2;q.ty+=d/2}}for(const p of a)p.ty=Math.max(10,Math.min(p.ty,end-p.h))}
   for(const p of a){const tx=left?12:W-12-p.w;p.t.style.transform=`translate(${tx}px,${p.ty}px)`;const ex=left?tx+p.w:tx,my=p.ty+p.h/2;
    p.l.children[0].setAttribute('points',`${ex},${my} ${ex+(left?12:-12)},${my} ${p.x},${p.y}`);p.l.children[1].setAttribute('cx',p.x);p.l.children[1].setAttribute('cy',p.y)}}};
 const loop=()=>{requestAnimationFrame(loop);
  if(go){go.k=Math.min(1,go.k+(calm?1:.045));const e=1-Math.pow(1-go.k,3);cam.position.lerpVectors(go.p0,go.p1,e);ctl.target.lerpVectors(go.t0,go.t1,e);if(go.k==1)go=null;dirty=true}
  ctl.update();if(dirty){dirty=false;ren.render(scene,cam);redraw()}};
 $('msg').remove();size();loop();
}catch(e){$('msg').textContent='Browserul acesta nu poate afișa modelul 3D. Lista de cabluri funcționează și fără el.';console.error(e)}

function shown(o){return view.s.includes(o.id)||sel==o.id}
function paint(){for(const o of items)for(const m of o.m||[]){const dim=sel&&sel!=o.id;m.material.transparent=!!dim;m.material.opacity=dim?.12:1;m.material.depthWrite=!dim}
 dirty=true}
function pick(id){sel=id==sel?null:id;for(const o of items){const li=$('i-'+o.id),on=o.id==sel;li.classList.toggle('on',on);li.firstChild.setAttribute('aria-expanded',on);if(on){const a=$('list');if(a.scrollHeight>a.clientHeight+4)a.scrollTo({top:Math.max(0,li.offsetTop-a.offsetTop-60),behavior:calm?'auto':'smooth'})}}paint()}
function place(now){if(!cam)return;const f=Math.max(1,1.28/cam.aspect),t=new THREE.Vector3(...view.t),p=new THREE.Vector3(...view.p).sub(t).multiplyScalar(f).add(t);
 if(now){cam.position.copy(p);ctl.target.copy(t);go=null;ctl.update()}else go={k:0,p0:cam.position.clone(),t0:ctl.target.clone(),p1:p,t1:t};dirty=true}
function lid(){if(!lidG)return;const shut=$('lid').checked;lidG.visible=shut||!!view.lift;setLift(shut?0:view.lift||0);by.met.m.forEach(m=>m.visible=lidG.visible);
 const l=lidG.children.find(c=>c.name=='lid');l.material.opacity=shut&&!$('ghost').checked?1:.35;l.material.transparent=l.material.opacity<1;l.material.depthWrite=!l.material.transparent;dirty=true}
function ghost(){if(!ghostM)return;const g=$('ghost').checked;ghostM.material.transparent=g;ghostM.material.opacity=g?.22:1;ghostM.material.depthWrite=!g;lid()}
function show(i,now){view=views[i];views.forEach((v,k)=>$('v'+k).setAttribute('aria-pressed',k==i));$('lid').checked=!!view.shut;if(sel)pick(sel);window.setBare&&setBare(!!view.bare);lid();place(now)}
views.forEach((v,i)=>$('v'+i).onclick=()=>show(i));
items.forEach(o=>{$('i-'+o.id).firstChild.onclick=()=>pick(o.id);$('t-'+o.id).onclick=()=>pick(o.id)});
$('lid').onchange=lid;$('ghost').onchange=ghost;
show(0,true);
window.go3d={show,pick,items};
}
