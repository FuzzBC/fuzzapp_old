// Scene units are mm. Board: x 0..100 to the right, y 0..70 up the screen, z up. PCB data has y down, hence Y().
{
const $=i=>document.getElementById(i), Y=y=>70-y, H=1.6;
const key=p=>p.r+'-'+p.p, byKey={}; PCB.pads.forEach(p=>byKey[key(p)]=p);
const POWER={'GND':'GND (minus)','+5V':'5 V','+3V3':'3,3 V pentru senzori','ARD_3V3':'3,3 V din Arduino','EXT_3V3':'3,3 V din mufa verde','+12V':'12 V'};
const ROLE={A3:'spune dacă televizorul e pornit',A1:'senzorul de lumină',D8:'senzorul de mișcare de la pat',D4:'senzorul de mișcare COM',SCL:'ceasul pentru senzorul BME280',SDA:'datele de la senzorul BME280',D11:'banda LED din spate',D10:'banda LED din față',D7:'banda LED HeartBeat',D5:'liber',D6:'liber',D9:'liber',A2:'liber'};
const CODE={A3:'TV_PIN, 17 (adică A3)',A1:'LIGHT_SENSOR_PIN, A1',D8:'MOTION_PIN_BED, 8',D4:'MOTION_PIN_COM, 4',SCL:'magistrala I²C (Wire)',SDA:'magistrala I²C (Wire)',D11:'LED_PIN_BACK, 11',D10:'LED_PIN_FRONT, 10',D7:'LED_PIN_HB, 7'};
const NOTE={A1:'Senzorul de lumină are nevoie de o rezistență spre GND. Locul ei e RP2, acum gol. Dacă rezistența nu e deja în senzor, o pui aici și unești JP2 spre „−”.',
 SCL:'Dacă modulul BME280 nu are rezistențe pull-up, le pui la RP5 și RP6 și unești JP5 și JP6 spre „+”.',
 A3:'Pe montajul vechi, la A3 par să fie o rezistență spre GND și o diodă. Pe placă e un singur loc, RP1, deci dioda nu are locul ei.',
 D4:'Pe montajul vechi, la D4 par să fie o rezistență și o diodă. Pe placă e un singur loc, RP4, deci dioda nu are locul ei.'};
NOTE.SDA=NOTE.SCL;
const COMP={J1:'Mufa verde, alimentare',J2:'Mufa TV',J3:'Mufa Lumină',J4:'Mufa PIR BED',J5:'Mufa COM + BME',J6:'Mufa LED',JP14:'Jumper 3,3 V',C1:'Condensator 1000 µF',D1:'LED „5V OK”',R1:'Rezistența LED-ului, 1 kΩ'};
const sigOf={}; PCB.sig.forEach(s=>{sigOf[s.a]=sigOf[s.j]=sigOf[s.pull]=s});
const isArd=r=>/^J1[1-8]$/.test(r), isPlug=r=>/^J[1-6]$/.test(r);
const esc=s=>String(s).replace(/[&<>"]/g,c=>'&#'+c.charCodeAt(0)+';');
const nice=n=>POWER[n]||(n=='LEDA'?'LED-ul „5V OK”':n.startsWith('PULL')?'rezistența spre + sau − a lui '+sigOf[n].a:n.startsWith('J_')?sigOf[n].a+', partea dinspre mufă':n);
function comp(p){const r=p.r,n=+r.replace(/\D/g,'');
 if(COMP[r])return COMP[r];
 if(isArd(r))return 'Clema Arduino';
 if(/^X/.test(r))return 'Pin de verificare';
 if(/^RS/.test(r))return `Rezistență în serie ${r}, `+(PCB.sig[n-1].rs?'330 Ω':'loc liber');
 if(/^RP/.test(r))return `Rezistență spre + sau −, ${r}, loc liber`;
 if(/^JS/.test(r))return `Punte ${r}, pe spate`;
 if(/^JP/.test(r))return `Punte ${r}, alegi + sau −`;
 return p.n?'Punct de lipit fir':'Gaură liberă'}
function title(p){
 if(isArd(p.r))return 'Clema '+p.t;
 if(isPlug(p.r)||p.r=='JP14')return `${COMP[p.r]}, pinul ${p.p}`;
 if(/^X/.test(p.r))return `Pin de verificare ${p.t||nice(p.n)}, lângă ${COMP[{X2:'J2',X3:'J3',X4:'J4',X5:'J5',X6:'J6'}[p.r]||'J1'].replace('Mufa','mufa').replace(', alimentare','')}`;
 if(p.r=='C1')return 'Condensator, '+(p.p=='1'?'plus':'minus');
 if(p.r=='D1')return 'LED, '+(p.p=='1'?'minus (catod)':'plus (anod)');
 if(/^TP/.test(p.r))return p.n?'Punct de lipit '+(p.t||nice(p.n)):'Gaură liberă';
 return `${p.r}, capătul ${p.p}`}
const short=p=>isArd(p.r)?'clema '+p.t:isPlug(p.r)?`${COMP[p.r].replace('Mufa ','').replace(', alimentare','')} · ${p.p}`:title(p);
const on=n=>PCB.pads.filter(p=>p.n==n);
// the net at the other end of a closed bridge or a fitted part
function next(n){const s=sigOf[n];
 if(s&&!n.startsWith('PULL'))return{n:n==s.a?s.j:s.a,by:s.rs?`rezistența RS${s.n}, 330 Ω`:`puntea JS${s.n}, închisă din fabricație`,ohm:s.rs?'aproximativ 330 Ω':'aproape 0 Ω (bip)'};
 if(n=='ARD_3V3'||n=='+3V3')return{n:n=='+3V3'?'ARD_3V3':'+3V3',by:'jumperul JP14 pus pe „ARD”',ohm:'aproape 0 Ω (bip), cu jumperul pus'};
 return null}
const dec=(v,n=0)=>v.toLocaleString('ro',{maximumFractionDigits:n});

// ---------- side panel ----------
const chips=l=>'<div class="ch">'+l.map(p=>`<button data-k="${key(p)}">${esc(p.p)} · ${esc(p.t||tag(p.n))}</button>`).join('')+'</div>';
const tag=n=>({'+5V':'5V','+3V3':'3V3','ARD_3V3':'3V3','EXT_3V3':'3V3','+12V':'12V','GND':'GND'}[n]||(sigOf[n]?sigOf[n].a:n));
function home(){const s=PCB.stat;
 $('info').innerHTML=`<h2>Traseele sunt corecte</h2>
 <p>Am urmărit cuprul din fișierul plăcii, bucată cu bucată, și l-am comparat cu schema și cu pinii din codul Arduino.</p>
 <ul class="ck"><li>Niciun scurtcircuit între cele ${s.nets} de legături.</li><li>Niciun traseu întrerupt, pe ${s.pads} de pini legați.</li><li>Toți cei ${s.sch} de pini din schemă sunt la locul lor pe placă.</li><li>Cei 7 pini din codul Arduino ajung la mufele potrivite.</li><li>Cele ${s.labels} de etichete verificate arată semnalul corect.</li><li>Distanța minimă între două legături: ${dec(s.gap,2)} mm.</li></ul>
 <h3>De lămurit înainte să comanzi</h3>
 <ul class="ck"><li class="w"><strong>Diodele de la A3 și D4.</strong> Pe montajul vechi par să fie două, dar placa nu are loc pentru ele. Verifică dacă sunt necesare.</li><li class="w"><strong>Lumina, A1.</strong> Trebuie o rezistență spre GND, în senzor sau la RP2.</li><li class="w"><strong>BME280, SCL și SDA.</strong> Trebuie rezistențe pull-up, pe modul sau la RP5 și RP6.</li></ul>
 <p class="dim" style="margin-top:10px">Nu am putut verifica dacă piesele cumpărate se potrivesc fizic în găuri.</p>
 <h3>Alege un pin</h3>`+
 [['J1','de la stânga la dreapta'],['J2',''],['J3',''],['J4',''],['J5',''],['J6','']].map(([r,x])=>`<div class="row"><span><strong>${COMP[r]}</strong>${x?', '+x:''}</span>${chips(PCB.pads.filter(p=>p.r==r))}</div>`).join('')+
 `<div class="row"><span><strong>Cleme Arduino</strong></span><div class="ch">${PCB.pads.filter(p=>isArd(p.r)).sort((a,b)=>a.x-b.x).map(p=>`<button data-k="${key(p)}">${p.t}</button>`).join('')}</div></div>`}
function detail(p){
 const s=sigOf[p.n],nx=p.n&&next(p.n),N=PCB.nets[p.n],pull=p.n.startsWith('PULL');
 let h=`<button class="back" data-k="">← Toată placa</button><h2>${esc(title(p))}</h2><p class="dim">${esc(comp(p))}</p>`;
 if(!p.n){$('info').innerHTML=h+'<p>Nu e legată la nimic. O folosești cum vrei, de exemplu ca să adaugi o piesă.</p>';return}
 const role=pull?`Aici vine rezistența opțională spre 3,3 V sau GND a semnalului ${s.a}. Cât timp locul e gol, nu are niciun efect.`:s?`Semnalul <strong>${s.a}</strong>: ${ROLE[s.a]}.`:p.n=='LEDA'?'Leagă rezistența R1 de LED-ul care arată că placa are 5 V.':`Alimentare: <strong>${POWER[p.n]}</strong>.`;
 h+=`<p>${role}</p>`;
 if(p.n=='EXT_3V3')h+='<p>Rămâne nefolosit cât timp jumperul JP14 stă pe „ARD”.</p>';
 if(p.n=='+12V'&&isArd(p.r))h+='<p><strong>Las-o goală.</strong> Arduino primește deja 5 V. Nu le lega pe amândouă.</p>';
 // where it goes
 const pick=n=>on(n).filter(q=>isPlug(q.r)||isArd(q.r)||/^X/.test(q.r)||/^(C1|D1|R1|JP14)$/.test(q.r)||(sigOf[n]&&/^TP/.test(q.r)));
 const li=q=>`<li><button data-k="${key(q)}">${esc(title(q))}</button></li>`;
 const ord=q=>isPlug(q.r)?0:/^X/.test(q.r)?1:/^TP/.test(q.r)?2:isArd(q.r)?3:4;
 const A=pick(p.n).filter(q=>q!=p).sort((a,b)=>ord(a)-ord(b));
 h+='<h3>Unde ajunge</h3>';
 h+=A.length?`<p class="dim">Direct prin cupru:</p><ol>${A.map(li).join('')}</ol>`:'<p>Direct prin cupru, la nicio altă mufă sau clemă.</p>';
 if(nx)h+=`<p class="dim">Mai departe, prin ${nx.by}:</p><ol>${pick(nx.n).sort((a,b)=>ord(a)-ord(b)).map(li).join('')}</ol>`;
 // checks
 h+=`<h3>Verificare</h3><ul class="ck">`+(p.s?'<li>Pe placă e la fel ca în schemă.</li>':'<li class="dim">Punct de lipit, desenat doar pe placă.</li>')+`<li>Cuprul ajunge la toți cei ${on(p.n).length} pini ai legăturii.</li><li>Nu atinge nicio altă legătură.</li>`+(p.t?`<li>Eticheta de pe placă, „${esc(p.t)}”, e corectă.</li>`:'')+(s&&CODE[s.a]&&!pull?`<li>În codul Arduino: ${CODE[s.a]}.</li>`:'')+(s&&NOTE[s.a]?`<li class="w">${NOTE[s.a]}</li>`:'')+'</ul>';
 // meter
 const far=(nx?on(nx.n):[]).filter(q=>isPlug(q.r)||isArd(q.r)).concat(A.filter(q=>isPlug(q.r)||isArd(q.r))).find(q=>q!=p&&(isPlug(p.r)?isArd(q.r):isPlug(q.r)))||A[0];
 const thr=far&&nx&&far.n==nx.n, bad=p.n=='GND'?'5V, 3V3 și 12V':p.n=='+5V'?'GND, 3V3 și 12V':'GND și 5V';
 h+='<h3>Cu multimetrul</h3><p class="dim">Fără curent, cu Arduino și cablurile scoase.</p><table>'+(far?`<tr><th>Până la ${esc(short(far))}</th><td>${thr?nx.ohm:'aproape 0 Ω (bip)'}</td></tr>`:'')+`<tr><th>Până la ${bad}</th><td>fără bip${p.n=='+5V'||p.n=='GND'?'; între 5V și GND poate suna scurt, cât se încarcă condensatorul':''}</td></tr></table>`;
 const side=[N.F&&`${dec(N.F)} mm pe față`,N.B&&`${dec(N.B)} mm pe spate`].filter(Boolean).join(', ');
 h+=`<h3>Date</h3><table><tr><th>Traseu</th><td>${p.n=='GND'?'toată suprafața de cupru, pe ambele fețe':`${side||'fără'}<br>${N.w?`lățime ${dec(N.w,1)} mm`:''}`}</td></tr><tr><th>Gaură</th><td>${p.d?dec(p.d,2)+' mm':'fără, doar pe suprafață'}</td></tr><tr><th>Nume în KiCad</th><td>${esc(p.r)}, pin ${esc(p.p)}, ${esc(p.n)}</td></tr></table>`;
 $('info').innerHTML=h}

// ---------- 3D ----------
let sel=null,dirty=true,go=null,cam,ctl,paint=()=>{},ready=false;
const stage=$('stage'),calm=matchMedia('(prefers-reduced-motion:reduce)').matches;
const V=[{n:'Oblic',p:[50,-48,118],z:1.2},{n:'Față',p:[50,34.9,152]},{n:'Spate',p:[50,34.9,-152]},{n:'Mufe',p:[48,170,98],t:[48,42,0]},{n:'Cleme',p:[50,-96,96],t:[50,24,0]}];
$('views').innerHTML=V.map((v,i)=>`<button id="v${i}" aria-pressed="false">${v.n}</button>`).join('');
try{
 const ren=new THREE.WebGLRenderer({antialias:true,alpha:true}); ren.setPixelRatio(Math.min(devicePixelRatio,2)); ren.outputEncoding=THREE.sRGBEncoding; stage.prepend(ren.domElement);
 const scene=new THREE.Scene(); cam=new THREE.PerspectiveCamera(32,1,2,2000); cam.up.set(0,0,1);
 ctl=new THREE.OrbitControls(cam,ren.domElement); ctl.enableDamping=!calm; ctl.minDistance=15; ctl.maxDistance=420;
 ctl.addEventListener('change',()=>dirty=true); ctl.addEventListener('start',()=>go=null);
 scene.add(new THREE.HemisphereLight('#ffffff','#b9c4be',.8));
 for(const[x,y,z,k]of[[-60,-80,200,.45],[80,120,-200,.4]]){const l=new THREE.DirectionalLight('#ffffff',k);l.position.set(x,y,z);scene.add(l)}
 const lin=c=>new THREE.Color(c).convertSRGBToLinear();
 const mat=(c,o={})=>new THREE.MeshLambertMaterial({color:lin(c),side:THREE.DoubleSide,...o});
 const ring=(x,y,r,n=20)=>Array.from({length:n},(_,i)=>new THREE.Vector2(x+r*Math.cos(i/n*2*Math.PI),y+r*Math.sin(i/n*2*Math.PI)));
 // joins many geometries into one mesh
 const join=l=>{const a=l.map(g=>g.index?g.toNonIndexed():g),n=a.reduce((s,g)=>s+g.attributes.position.count,0),P=new Float32Array(n*3),N=new Float32Array(n*3);let o=0;
  for(const g of a){P.set(g.attributes.position.array,o);N.set(g.attributes.normal.array,o);o+=g.attributes.position.array.length}
  const g=new THREE.BufferGeometry();g.setAttribute('position',new THREE.BufferAttribute(P,3));g.setAttribute('normal',new THREE.BufferAttribute(N,3));return g};
 const slab=(pts,z,t,holes=[])=>{const s=new THREE.Shape(pts);s.holes=holes.map(h=>new THREE.Path(h));const g=new THREE.ExtrudeGeometry(s,{depth:t,bevelEnabled:false,curveSegments:1});g.translate(0,0,z);return g};
 // outline of a convex polygon grown by radius r (one point gives a circle, two give a slot)
 const grow=(P,r)=>{if(!r)return P;const n=P.length;if(n==1)return ring(P[0].x,P[0].y,r,28);
  let A=0;P.forEach((p,i)=>{const q=P[(i+1)%n];A+=p.x*q.y-q.x*p.y});if(A<0)P=[...P].reverse();const out=[];
  P.forEach((p,i)=>{const a=P[(i+n-1)%n],b=P[(i+1)%n];let s=Math.atan2(p.y-a.y,p.x-a.x)-Math.PI/2,e=Math.atan2(b.y-p.y,b.x-p.x)-Math.PI/2;while(e<s-1e-9)e+=2*Math.PI;const k=Math.max(1,Math.ceil((e-s)/.26));for(let j=0;j<=k;j++){const t=s+(e-s)*j/k;out.push(new THREE.Vector2(p.x+r*Math.cos(t),p.y+r*Math.sin(t)))}});return out};
 const pts=a=>{const o=[];for(let i=0;i<a.length;i+=2)o.push(new THREE.Vector2(a[i],Y(a[i+1])));return o};
 // board
 const r=3,edge=[];for(const[x,y,a]of[[97,3,-.5],[97,67,0],[3,67,.5],[3,3,1]])for(let i=0;i<=8;i++){const t=(a+i/16)*Math.PI;edge.push(new THREE.Vector2(x+r*Math.cos(t),y+r*Math.sin(t)))}
 const boardM=mat('#0f5a3d',{transparent:true});
 const board=new THREE.Mesh(slab(edge,0,H,[...PCB.pads.filter(p=>p.d).map(p=>ring(p.x,Y(p.y),p.d/2,16)),...PCB.holes.map(h=>ring(h[0],Y(h[1]),h[2]/2,24))]),boardM); scene.add(board);
 // copper pour and white print, drawn once as pictures
 const K=Math.min(36,Math.floor(ren.capabilities.maxTextureSize/100));
 const pic=(z,draw)=>{const c=document.createElement('canvas');c.width=100*K;c.height=70*K;const g=c.getContext('2d');g.scale(K,K);draw(g);const t=new THREE.CanvasTexture(c);t.encoding=THREE.sRGBEncoding;t.anisotropy=ren.capabilities.getMaxAnisotropy();
  const m=new THREE.Mesh(new THREE.PlaneGeometry(100,70),new THREE.MeshBasicMaterial({map:t,transparent:true,depthWrite:false,side:z>0?THREE.FrontSide:THREE.BackSide}));m.position.set(50,35,z);m.renderOrder=1;scene.add(m);return m};
 const path=(g,a)=>{g.beginPath();for(let i=0;i<a.length;i+=2)g.lineTo(a[i],a[i+1])};
 const pour={};for(const l of'FB')pour[l]=pic(l=='F'?H+.012:-.012,g=>{g.fillStyle='#fff';for(const z of PCB.zones)if(z[0]==l){path(g,z[1]);g.closePath();g.fill()}
  g.globalCompositeOperation='destination-out';for(const p of PCB.pads)if(p.d){g.beginPath();g.arc(p.x,p.y,p.d/2,0,7);g.fill()}});
 const print=l=>g=>{g.fillStyle=g.strokeStyle='#f4f7f2';g.lineCap=g.lineJoin='round';for(const[s,a,w,f]of PCB.silk)if(s==l){path(g,a);g.lineWidth=w;g.stroke();if(f){g.closePath();g.fill()}}
  g.textAlign='center';g.textBaseline='middle';for(const[t,x,y,a,s,z]of PCB.text)if(s==l){g.save();g.translate(x,y);g.rotate(-a*Math.PI/180);g.scale(.1,.1);g.font=`600 ${z*13.5}px Inter,Arial,sans-serif`;g.fillText(t,0,z*.6);g.restore()}};
 pic(H+.03,print('F')).renderOrder=2;pic(-.03,print('B')).renderOrder=2;
 // copper, one mesh per net and side
 const nets={},C={F:'#e8413c',B:'#3f8cff',P:'#d9b04a'};
 const T=.09;
 for(const n of['',...Object.keys(PCB.nets)])nets[n]={g:{F:[],B:[],P:[]}};
 for(const[x1,y1,x2,y2,w,l,n]of PCB.tracks)nets[n].g[l].push(slab(grow([new THREE.Vector2(x1,Y(y1)),new THREE.Vector2(x2,Y(y2))],w/2),l=='F'?H:-T,T));
 const barrel=(x,y,r)=>{const g=new THREE.CylinderGeometry(r,r,H+2*T,14,1,true);g.rotateX(Math.PI/2);g.translate(x,y,H/2);return g};
 for(const[x,y,d,h,n]of PCB.vias){nets[n].g.P.push(slab(ring(x,Y(y),d/2),H,T*.6,[ring(x,Y(y),h/2,12)]),slab(ring(x,Y(y),d/2),-T*.6,T*.6,[ring(x,Y(y),h/2,12)]),barrel(x,Y(y),h/2))}
 for(const p of PCB.pads){const hole=p.d?[ring(p.x,Y(p.y),p.d/2,18)]:[];
  for(const[a,rr]of p.S)for(const l of p.l)nets[p.n].g.P.push(slab(grow(pts(a),rr),l=='F'?H:-T*1.4,T*1.4,hole));if(p.d)nets[p.n].g.P.push(barrel(p.x,Y(p.y),p.d/2))}
 const hit=[];
 for(const n in nets){const o=nets[n];o.m={};for(const k in o.g)if(o.g[k].length){const m=new THREE.Mesh(join(o.g[k]),mat(C[k]));m.userData={net:n,k};o.m[k]=m;scene.add(m);hit.push(m)}delete o.g}
 // dark hole mouths, so the copper that runs under a drill hole stays hidden
 const mouths=[];for(const[x,y,d]of[...PCB.pads.filter(p=>p.d).map(p=>[p.x,p.y,p.d]),...PCB.vias.map(v=>[v[0],v[1],v[3]])])for(const z of[H+.1,-.1]){const g=new THREE.CircleGeometry(d/2,18);g.translate(x,Y(y),z);mouths.push(g)}
 scene.add(new THREE.Mesh(join(mouths),mat('#0b1a13')));
 // factory-closed bridges on the back
 const js=mat('#d9b04a');for(const s of PCB.sig)if(s.js){const a=byKey[`JS${s.n}-1`],b=byKey[`JS${s.n}-2`],m=new THREE.Mesh(new THREE.BoxGeometry(.6,Math.abs(a.y-b.y),T*1.4),js);m.position.set(a.x,Y((a.y+b.y)/2),-T*.7);scene.add(m)}
 // parts
 const parts=new THREE.Group();scene.add(parts);const pm={};
 const M=c=>pm[c]||(pm[c]=mat(c)),add=(g,c,ref)=>{const m=new THREE.Mesh(g,M(c));m.userData.ref=ref;parts.add(m);return m};
 const box=(x0,y0,z0,x1,y1,z1,c,ref)=>{const g=new THREE.BoxGeometry(x1-x0,y1-y0,z1-z0);g.translate((x0+x1)/2,(y0+y1)/2,(z0+z1)/2);return add(g,c,ref)};
 const cyl=(x,y,z0,z1,rr,c,ref)=>{const g=new THREE.CylinderGeometry(rr,rr,z1-z0,28);g.rotateX(Math.PI/2);g.translate(x,y,(z0+z1)/2);return add(g,c,ref)};
 const GOLD='#e3c063',STEEL='#c6ccd2',BLACK='#1b1f1d',CREAM='#f1ecdc',GREEN='#3da35d';
 const of=ref=>PCB.pads.filter(p=>p.r==ref);
 for(const ref in PCB.body){const[a,b0,c,d0]=PCB.body[ref],y0=Y(d0),y1=Y(b0),P=of(ref),z=H+.1;
  if(/^J[2-6]$/.test(ref)){const h=z+7,w=.8;box(a,y0,z,c,y1,z+1,CREAM,ref);box(a,y0,z,a+w,y1,h,CREAM,ref);box(c-w,y0,z,c,y1,h,CREAM,ref);box(a,y0,z,c,y0+w,h,CREAM,ref);box(a,y1-w,z,c,y1,h,CREAM,ref);
   for(const p of P)box(p.x-.32,Y(p.y)-.32,-2.2,p.x+.32,Y(p.y)+.32,h-1.5,GOLD,ref)}
  else if(ref=='J1'){box(a,y0,z,c,y1,z+8.4,GREEN,ref);for(const p of P){box(p.x-2,y0-.05,z+1.6,p.x+2,y0+.3,z+7,BLACK,ref);box(p.x-.5,y0-.2,z+3.6,p.x+.5,y0+2,z+4.6,GOLD,ref);box(p.x-.5,Y(p.y)-.5,-2.4,p.x+.5,Y(p.y)+.5,z,GOLD,ref)}}
  else if(isArd(ref)){box(a+.05,y0,z,c-.05,y1,z+8.5,GREEN,ref);for(const p of P){cyl(p.x,Y(p.y),z+8.5,z+8.6,1.35,STEEL,ref);box(p.x-1.2,Y(p.y)-.2,z+8.6,p.x+1.2,Y(p.y)+.2,z+8.65,BLACK,ref);box(p.x-1.2,y0-.05,z+1,p.x+1.2,y0+.2,z+4,BLACK,ref);cyl(p.x,Y(p.y),-2.2,z,.45,STEEL,ref)}}
  else if(/^X|^JP14/.test(ref)){box(a,y0,z,c,y1,z+2.4,BLACK,ref);for(const p of P)box(p.x-.32,Y(p.y)-.32,-1.8,p.x+.32,Y(p.y)+.32,z+8.3,GOLD,ref);
   if(ref=='JP14'){const[p,q]=P;box(p.x-1.1,Y(p.y)-1.2,z+2.6,q.x+1.1,Y(p.y)+1.2,z+8.6,'#2467c9',ref)}}
  else if(ref=='C1'){cyl((a+c)/2,(y0+y1)/2,z,z+12.5,5,'#243a78',ref);cyl((a+c)/2,(y0+y1)/2,z+12.5,z+12.6,4.4,STEEL,ref);P.forEach(p=>cyl(p.x,Y(p.y),-1.8,z,.3,STEEL,ref))}
  else if(ref=='D1'){const x=(a+c)/2,y=(y0+y1)/2;cyl(x,y,z,z+3.6,1.5,'#d6202a',ref);const g=new THREE.SphereGeometry(1.5,20,12);g.translate(x,y,z+3.6);add(g,'#d6202a',ref);P.forEach(p=>cyl(p.x,Y(p.y),-1.8,z,.25,STEEL,ref))}}
 for(const ref of['R1',...PCB.sig.filter(s=>s.rs).map(s=>'RS'+s.n)]){const[p,q]=of(ref),v=p.y==q.y,g=new THREE.CylinderGeometry(1.2,1.2,6.3,20),w=new THREE.CylinderGeometry(.3,.3,10.16,10),x=(p.x+q.x)/2,y=Y((p.y+q.y)/2);for(const k of[g,w]){if(v)k.rotateZ(Math.PI/2);k.translate(x,y,H+1.4)}add(g,'#5aa6d8',ref);add(w,STEEL,ref);
  (ref=='R1'?['#7a4a1c',BLACK,'#c0272d']:['#e8791e','#e8791e','#7a4a1c']).forEach((c,i)=>{const b=new THREE.CylinderGeometry(1.24,1.24,.6,20);if(v)b.rotateZ(Math.PI/2);b.translate(x+(v?(i-1)*1.5:0),y+(v?0:(1-i)*1.5),H+1.4);add(b,c,ref)});for(const s of[p,q])cyl(s.x,Y(s.y),-1.8,H+1.4,.3,STEEL,ref)}
 const mark=new THREE.Mesh(new THREE.TorusGeometry(1,.16,10,40),new THREE.MeshBasicMaterial({color:'#ffffff',depthTest:false,transparent:true}));mark.renderOrder=9;mark.visible=false;scene.add(mark);
 // look
 const set=(m,c,o)=>{m.color.copy(lin(c));m.opacity=o;const t=o<1;if(m.transparent!=t){m.transparent=t;m.needsUpdate=true}m.depthWrite=!t};
 let ends=[];
 paint=()=>{const n=sel&&sel.n,nx=n&&next(n),thru=$('thru').checked,vis={F:$('tF').checked,B:$('tB').checked,P:true};
  for(const k in nets){const lit=n&&k==n,cont=nx&&k==nx.n;for(const s in nets[k].m){const m=nets[k].m[s];m.visible=vis[s];
   // just under 1: drawn after the copper pour, so the trace shows through the board
   if(lit)set(m.material,'#ffd21f',.999);else if(cont)set(m.material,'#ff8a1f',.999);else set(m.material,C[s],n&&s!='P'?.22:1);m.material.depthTest=!(lit||cont)||n=='GND';m.renderOrder=lit?6:cont?5:0;m.material.emissive.copy(lin(lit?'#5c4700':cont?'#5a2a00':'#000000'))}}
  for(const l of'FB'){pour[l].visible=vis[l];const g=n=='GND';pour[l].material.color.copy(lin(g?'#c9a21a':'#2c8a62'));pour[l].material.opacity=g?.85:thru?.12:.8}
  boardM.opacity=thru?.3:1;boardM.transparent=thru;boardM.depthWrite=!thru;boardM.needsUpdate=true;
  parts.visible=$('parts').checked;for(const c in pm)set(pm[c],c,sel?.16:thru?.35:1);
  mark.visible=!!sel;if(sel){mark.position.set(sel.x,Y(sel.y),sel.l=='B'?-.2:H+.2);const[a,rr]=sel.S[0];mark.scale.setScalar(Math.max(1.1,rr+.5,1.5))}
  ends=!sel?[]:[sel];if(n&&!POWER[n]||n=='ARD_3V3')for(const q of[...on(n),...(nx?on(nx.n):[])])if(q!=sel&&(isPlug(q.r)||isArd(q.r)))ends.push(q);
  if(POWER[n])for(const q of on(n))if(q!=sel&&!ends.includes(q)&&(isPlug(q.r)||isArd(q.r)))ends.push(q);
  $('tags').innerHTML=ends.map((q,i)=>`<span${i?'':' class="sel"'}>${esc(short(q))}</span>`).join('');dirty=true};
 // picking
 const ray=new THREE.Raycaster();let dn;
 const nearest=(x,y,f)=>{let b,bd=1e9;for(const p of PCB.pads)if(f(p)){const d=Math.hypot(p.x-x,Y(p.y)-y);if(d<bd){bd=d;b=p}}return[b,bd]};
 ren.domElement.addEventListener('pointerdown',e=>dn=[e.clientX,e.clientY]);
 ren.domElement.addEventListener('pointerup',e=>{if(!dn||Math.hypot(e.clientX-dn[0],e.clientY-dn[1])>6)return;const b=stage.getBoundingClientRect();
  ray.setFromCamera({x:(e.clientX-b.left)/b.width*2-1,y:1-(e.clientY-b.top)/b.height*2},cam);
  // once a pin is chosen the parts are see-through, so clicks pass through them
  const h=ray.intersectObjects([...hit.filter(m=>m.visible),board,...(parts.visible&&!sel?parts.children:[])])[0];if(!h)return choose(null);
  const{x,y}=h.point,u=h.object.userData;let p;
  if(u.ref)[p]=nearest(x,y,q=>q.r==u.ref);
  else{const back=h.point.z<H/2,[q,d]=nearest(x,y,q=>back?q.l.includes('B'):q.l.includes('F'));if(d<1.45)p=q;else if(u.net)[p]=nearest(x,y,q=>q.n==u.net)}
  choose(p||null)});
 const v3=new THREE.Vector3();
 const tags=()=>{const W=stage.clientWidth,Q=stage.clientHeight,back=cam.position.z<0,put=[];[...$('tags').children].forEach((t,i)=>{const p=ends[i];v3.set(p.x,Y(p.y),back?-2:H+2).project(cam);let x=(v3.x+1)/2*W+12,y=(1-v3.y)/2*Q-32;const w=t.offsetWidth,h=t.offsetHeight;x=Math.max(6,Math.min(x,W-w-6));
  for(let k=0;k<12;k++){const o=put.find(o=>x<o.x+o.w+4&&o.x<x+w+4&&y<o.y+o.h+3&&o.y<y+h+3);if(!o)break;y=o.y-h-4}put.push({x,y,w,h});t.style.transform=`translate(${x}px,${y}px)`})};
 const size=()=>{const w=stage.clientWidth,h=stage.clientHeight;ren.setSize(w,h);cam.aspect=w/h;cam.updateProjectionMatrix();dirty=true};
 let first=true;const ro=new ResizeObserver(()=>{size();if(first){first=false;view(0,true)}});ro.observe(stage);
 const loop=()=>{requestAnimationFrame(loop);
  if(go){go.k=Math.min(1,go.k+(calm?1:.05));const e=1-(1-go.k)**3;const q=new THREE.Vector3().lerpVectors(go.t0,go.t1,e);
   cam.position.copy(q).add(new THREE.Vector3().setFromSpherical(new THREE.Spherical(go.a[0]+(go.b[0]-go.a[0])*e,go.a[1]+(go.b[1]-go.a[1])*e,go.a[2]+(go.b[2]-go.a[2])*e)).applyAxisAngle(new THREE.Vector3(1,0,0),Math.PI/2));ctl.target.copy(q);if(go.k==1)go=null;dirty=true}
  ctl.update();if(dirty){dirty=false;ren.render(scene,cam);tags()}};
 $('msg').remove();size();ready=true;loop();
}catch(e){$('msg')&&($('msg').textContent='Browserul acesta nu poate afișa modelul 3D. Lista de pini din pagină funcționează și fără el.');console.error(e)}
function view(i,now){V.forEach((_,k)=>$('v'+k).setAttribute('aria-pressed',k==i));if(!ready)return;
 const v=V[i],t=new THREE.Vector3(...(v.t||[50,35,0])),f=Math.max(1,1.16/cam.aspect),d=new THREE.Vector3(...v.p).sub(t).multiplyScalar(f*(v.z||1));
 if(now){cam.position.copy(t).add(d);ctl.target.copy(t);ctl.update();dirty=true;return}
 const sph=w=>{const s=new THREE.Spherical().setFromVector3(w.clone().applyAxisAngle(new THREE.Vector3(1,0,0),-Math.PI/2));return[s.radius,s.phi,s.theta]};
 const a=sph(cam.position.clone().sub(ctl.target)),b=sph(d);while(b[2]-a[2]>Math.PI)b[2]-=2*Math.PI;while(b[2]-a[2]<-Math.PI)b[2]+=2*Math.PI;
 go={k:0,a,b,t0:ctl.target.clone(),t1:t}}
function choose(p,quiet){sel=p;p?detail(p):home();$('info').scrollTop=0;paint();if(!quiet)try{history.replaceState(null,'',p?'#'+key(p):location.pathname+location.search)}catch{}}
$('info').addEventListener('click',e=>{const b=e.target.closest('[data-k]');if(b)choose(byKey[b.dataset.k]||null)});
addEventListener('keydown',e=>{if(e.key=='Escape')choose(null)});
addEventListener('hashchange',()=>choose(byKey[location.hash.slice(1)]||null,true));
V.forEach((_,i)=>$('v'+i).onclick=()=>view(i));
for(const i of['parts','thru','tF','tB'])$(i).onchange=()=>paint();
choose(byKey[location.hash.slice(1)]||null,true);
window.pcb3d={choose:k=>choose(byKey[k]||null),view:i=>view(i,true)};
}
