// Board coordinates in mm: X right, Y back, Z up. Origin = front left corner, underside of the board.
{
const $=i=>document.getElementById(i),TH=1.6;
// ---------- what things are ----------
const SIG={A3:'TV pornit / oprit',A1:'senzor de lumină',D8:'PIR BED (mișcare la pat)',D4:'senzor de mișcare COM',SCL:'BME280, ceas I²C',SDA:'BME280, date I²C',D11:'banda LED din spate',D10:'banda LED din față',D7:'banda HeartBeat',D5:'liber',D6:'liber',D9:'liber',A2:'liber'};
const PAIR={J_TV:'A3',J_LUM:'A1',J_BED:'D8',J_COM:'D4',J_SCL:'SCL',J_SDA:'SDA',J_SPATE:'D11',J_FATA:'D10',J_HB:'D7',J_D5:'D5',J_D6:'D6',J_D9:'D9',J_A2:'A2'};
const POW={'+5V':['5 V','Vine din clema +5V, prin mufa de alimentare. Alimentează Arduino și senzorii.'],GND:['GND','Minusul comun. Ocupă tot cuprul rămas liber pe ambele fețe.'],'+12V':['12 V','Vine din clema +12V. Pe placă merge doar la clema 12V și la punctele de lipit.'],'+3V3':['3,3 V','Tensiunea pentru senzori. Are curent numai dacă jumperul JP14 este pus.'],ARD_3V3:['3,3 V din Arduino','Vine din pinul 3.3V al Arduino și ajunge la JP14.'],EXT_3V3:['3,3 V din mufă','Vine din mufa de alimentare și ajunge la JP14. La tine rămâne nefolosit.'],LEDA:['LED de control','Leagă rezistența R1 de LED-ul „5V OK”.']};
const NAME={J1:'Mufa de alimentare',J2:'Mufa TV',J3:'Mufa Lumină',J4:'Mufa PIR BED',J5:'Mufa COM + BME',J6:'Mufa LED',JP14:'Jumper 3V3',C1:'Condensator 1000 µF',D1:'LED „5V OK”',R1:'Rezistența LED-ului, 1 kΩ'};
const TEST={X1:'J1',X7:'J1',X8:'J1',X9:'J1',X2:'J2',X3:'J3',X4:'J4',X5:'J5',X6:'J6'};
const LEDS=['7','8','9'];
// values measured on the old board
const VAL={RS1:['Rezistență în serie TV, 2,2 kΩ','Trebuie lipită pentru TV. Taie și puntea JS1 de pe spate, altfel rezistența este ocolită.'],
 RP1:['Rezistență TV spre −, 2 kΩ','Trebuie lipită pentru TV, cu puntea JP1 legată spre −. Împreună cu RS1 coboară cei 5 V de la TV la cel mult 2,4 V.'],
 RP2:['Loc de rezistență pentru senzorul de lumină','Rămâne goală: senzorul de lumină are rezistența pe modulul lui.'],JP2:['Punte de lipit + / −','Rămâne deschisă, pentru că RP2 nu se lipește.'],
 JS1:['Punte în serie, pe spate','De tăiat: pe TV se pune rezistența RS1 de 2,2 kΩ.'],JP1:['Punte de lipit + / −','De legat mijlocul spre − (GND), pentru rezistența RP1 de 2 kΩ.'],
 RS3:['Rezistență în serie PIR BED, 2,2 kΩ','Opțională, valoarea de pe placa veche. Dacă o pui, taie puntea JS3 de pe spate.'],
 TP5:['Punct de lipit, rândul FIR','Aici se leagă și SCL de la senzorul INA219.'],TP6:['Punct de lipit, rândul FIR','Aici se leagă și SDA de la senzorul INA219.']};
const num=r=>r.replace(/^\D+/,'');
const what=p=>{const r=p.r,n=num(r);
 if(/^J1[1-8]$/.test(r))return'Clemă Arduino';if(NAME[r])return NAME[r];if(TEST[r])return'Pin de verificare, '+NAME[TEST[r]].toLowerCase().replace('tv','TV').replace('pir bed','PIR BED').replace('com + bme','COM + BME').replace('led','LED');
 if(VAL[r])return VAL[r][0];if(/^RS/.test(r))return LEDS.includes(n)?'Rezistență în serie, 330 Ω':'Loc pentru rezistență în serie';if(/^RP/.test(r))return'Loc pentru rezistență spre + sau −';
 if(/^JS/.test(r))return'Punte în serie, pe spate';if(/^JP/.test(r))return'Punte de lipit + / −';
 if(/^H/.test(r))return'Gaură de prindere M3';
 if(/^TP/.test(r))return n<=13?'Punct de lipit, rândul FIR':n<=17?'Ieșire liberă, de lipit':n<=41?'Punct de lipit pentru alimentare':'Gaură liberă, nelegată';return r};
const note=p=>{const n=num(p.r);if(VAL[p.r])return VAL[p.r][1];
 if(p.r=='JP14')return'Pune un jumper sau cositor între pinul din mijloc și cel dinspre „ARD”. Fără el, senzorii alimentați la 3,3 V nu merg.';
 if(/^RS/.test(p.r))return LEDS.includes(n)?'Trebuie lipită. Fără ea, semnalul nu ajunge la banda LED.':'Poate rămâne goală. Dacă pui o rezistență aici, taie puntea JS'+n+' de pe spate.';
 if(/^JS/.test(p.r))return'Vine legată din fabrică, deci semnalul trece direct. O tai doar dacă pui rezistența RS'+n+'.';
 if(/^RP/.test(p.r))return'Opțional. Rezistența lucrează doar dacă lipești și puntea JP'+n+' spre + sau spre −.';
 if(/^JP/.test(p.r))return'Vine deschisă. Lipești mijlocul de + (3,3 V) sau de − (GND) numai dacă pui rezistența RP'+n+'.';
 if(p.r=='J18'&&p.n=='3')return'Lasă această clemă goală: Arduino primește 5 V, niciodată și 12 V.';
 if(p.r=='J1'&&p.n=='1')return'Rămâne liber, pentru că placa ia 3,3 V din Arduino.';
 if(p.r=='C1')return p.n=='1'?'Aici intră piciorul lung, plus.':'Aici intră piciorul dinspre dunga condensatorului, minus.';
 if(p.r=='D1')return p.n=='1'?'Aici intră piciorul scurt al LED-ului, minus.':'Aici intră piciorul lung al LED-ului, plus.';return''};
const ARDPIN={'J17.2':'3V3','J18.1':'5V','J18.2':'GND','J18.3':'12V'};
const key=p=>p.r+'.'+p.n;
const label=p=>{const a=/^J1[1-8]$/.test(p.r);if(a)return'Arduino '+(ARDPIN[key(p)]||p.net);return(/^(TP|H)/.test(p.r)?'':p.r+' pin '+p.n+' · ')+(netName(p.net)||'nelegat')};
function netName(n){return POW[n]?POW[n][0]:PAIR[n]?PAIR[n]:/^PULL/.test(n)?'rezistență '+n.slice(4):n}
const pads=PCB.pads.filter(p=>p.r[0]!='H'),by={},nets={};
pads.forEach(p=>{by[key(p)]=p;(nets[p.net]=nets[p.net]||[]).push(p)});
const partner=n=>PAIR[n]||Object.keys(PAIR).find(k=>PAIR[k]==n);
// live check on the board data: same copper, or joined through a bridge / resistor
function link(a,b){const A=by[a],B=by[b];if(!A||!B||!A.net||!B.net)return null;if(A.net==B.net)return'direct';
 for(const p of nets[A.net]){if(!/^(JS|RS)/.test(p.r))continue;const q=pads.find(x=>x.r==p.r&&x!=p&&x.net==B.net);if(q){if(/^JS/.test(p.r))return'prin puntea '+p.r;if(LEDS.includes(num(p.r)))return'prin rezistența '+p.r+', 330 Ω'}}return null}
const EXP=[['Semnale',[['TV',['J11.1','J2.1']],['Lumină',['J11.2','J3.2']],['PIR BED',['J12.1','J4.3']],['Mișcare COM',['J12.2','J5.3']],['BME280, SCL',['J13.1','J5.4']],['BME280, SDA',['J13.2','J5.5']],['LED spate',['J14.1','J6.1']],['LED față',['J14.2','J6.2']],['HeartBeat',['J15.1','J6.3']]]],
 ['Alimentare',[['5 V spre Arduino',['J1.2','J18.1']],['5 V la PIR BED',['J1.2','J4.1']],['5 V la COM + BME',['J1.2','J5.1']],['GND spre Arduino',['J1.3','J18.2']],['GND la TV',['J1.3','J2.2']],['GND la PIR BED',['J1.3','J4.2']],['GND la COM + BME',['J1.3','J5.2']],['12 V spre clema 12V',['J1.4','J18.3']],['3,3 V din Arduino la JP14',['J17.2','JP14.1']],['3,3 V de la JP14 la Lumină',['JP14.2','J3.1']],['3,3 V de la JP14 la PIR BED',['JP14.2','J4.4']]]],
 ['Ieșiri libere',[['D5',['J15.2','TP14.1']],['D6',['J16.1','TP15.1']],['D9',['J16.2','TP16.1']],['A2',['J17.1','TP17.1']]]]];
const short=k=>{const p=by[k];return/^J1[1-8]$/.test(p.r)?label(p):/^TP/.test(p.r)?'punctul de lipit':p.r=='J1'?'mufa de alimentare, pin '+p.n:(NAME[p.r]||p.r).replace(/^M/,'m').replace(/^J/,'j')+', pin '+p.n};
const YES='<svg viewBox="0 0 18 18" role="img" aria-label="corect"><circle cx="9" cy="9" r="9" fill="var(--ok)"/><path d="M4.5 9.3l3 3 6-6.6" fill="none" stroke="var(--bg)" stroke-width="2"/></svg>',NO='<svg viewBox="0 0 18 18" role="img" aria-label="greșit"><circle cx="9" cy="9" r="9" fill="#d81e2c"/><path d="M5.5 5.5l7 7m0-7l-7 7" stroke="#fff" stroke-width="2"/></svg>';
let good=0,all=0;
const rows=EXP.map(([t,l])=>`<h3>${t}</h3><div class="rows">`+l.map(([n,[a,b]])=>{const k=link(a,b);all++;if(k)good++;return`<button data-k="${a}">${k?YES:NO}<span>${n}<small>${short(a)} → ${short(b)}${k?(k=='direct'?'':', '+k):': lipsește legătura'}</small></span></button>`}).join('')+'</div>').join('');
$('check').innerHTML=`<h2>${good} din ${all} legături sunt corecte</h2><p class="dim">Compar fișierul plăcii cu ce trebuie să lege. Apasă un rând ca să vezi traseul.</p><p class="dim">KiCad: niciun traseu întrerupt și niciun scurtcircuit. Placa nu a fost încă fabricată sau măsurată.</p>`+rows+'<h3>De făcut la lipit</h3><div class="rows">'+[['JP14.2','Jumper pe JP14, spre „ARD”','altfel nu ai 3,3 V la senzori'],['RS7.1','Rezistențele RS7, RS8, RS9 de 330 Ω','altfel nu ajunge semnalul la LED-uri'],['RS1.1','TV: RS1 = 2,2 kΩ și tai JS1 pe spate','coboară semnalul de la TV, maximum 5 V'],['RP1.1','TV: RP1 = 2 kΩ și legi JP1 spre −','înainte să conectezi cablul TV'],['C1.1','Condensatorul C1, cu plusul corect','piciorul lung la +']].map(([k,a,b])=>`<button data-k="${k}"><span></span><span>${a}<small>${b}</small></span></button>`).join('')+'</div>';

let sel=null,selNet=null,draw=()=>{};
const TAGS=[];
let S={};
try{
 const stage=$('stage'),calm=matchMedia('(prefers-reduced-motion:reduce)').matches;
 const ren=new THREE.WebGLRenderer({antialias:true});ren.setPixelRatio(Math.min(devicePixelRatio,2));ren.setClearColor('#0b1020');stage.prepend(ren.domElement);
 const scene=new THREE.Scene(),cam=new THREE.PerspectiveCamera(30,1,2,1500);cam.up.set(0,0,1);
 const ctl=new THREE.OrbitControls(cam,ren.domElement);ctl.enableDamping=!calm;ctl.minDistance=18;ctl.maxDistance=420;ctl.screenSpacePanning=true;
 let dirty=true,go=null;ctl.addEventListener('change',()=>dirty=true);ctl.addEventListener('start',()=>go=null);
 scene.add(new THREE.HemisphereLight('#ffffff','#7c86a8',.8));const sun=new THREE.DirectionalLight('#fff',.5);sun.position.set(-60,-90,200);scene.add(sun);
 const flat=(c,o={})=>new THREE.MeshBasicMaterial({color:c,side:THREE.DoubleSide,...o});
 // board body, translucent so that both copper faces show
 const R=3,sh=new THREE.Shape();sh.moveTo(R,0);sh.lineTo(100-R,0);sh.absarc(100-R,R,R,-Math.PI/2,0);sh.lineTo(100,70-R);sh.absarc(100-R,70-R,R,0,Math.PI/2);sh.lineTo(R,70);sh.absarc(R,70-R,R,Math.PI/2,Math.PI);sh.lineTo(0,R);sh.absarc(R,R,R,Math.PI,Math.PI*1.5);
 for(const h of PCB.pads.filter(p=>p.r[0]=='H')){const q=new THREE.Path();q.absarc(...h.p,1.6,0,Math.PI*2,true);sh.holes.push(q)}
 const body=new THREE.Mesh(new THREE.ExtrudeGeometry(sh,{depth:TH,bevelEnabled:false,curveSegments:14}),new THREE.MeshLambertMaterial({color:'#17553a',transparent:true,opacity:.32,depthWrite:false,side:THREE.DoubleSide}));body.renderOrder=1;scene.add(body);
 // printed text on the front
 const tx=new THREE.TextureLoader().load(SILK,()=>dirty=true);tx.anisotropy=ren.capabilities.getMaxAnisotropy();
 const silk=new THREE.Mesh(new THREE.PlaneGeometry(100.076,70.0786),new THREE.MeshBasicMaterial({map:tx,transparent:true,depthWrite:false}));silk.position.set(50,35,TH+.09);silk.renderOrder=6;scene.add(silk);
 const COL={F:'#f0532d',B:'#3f8cff'},HOT={F:'#ffd23e',B:'#ffef9e'},Z={F:TH+.035,B:-.035};
 // copper per net and layer
 const cu={};
 const bucket=(net,l)=>cu[net+'|'+l]=cu[net+'|'+l]||{net,l,v:[]};
 const disc=(v,x,y,z,r,a0=0,a1=Math.PI*2,n=14)=>{for(let i=0;i<n;i++){const a=a0+(a1-a0)*i/n,b=a0+(a1-a0)*(i+1)/n;v.push(x,y,z,x+r*Math.cos(a),y+r*Math.sin(a),z,x+r*Math.cos(b),y+r*Math.sin(b),z)}};
 for(const[x0,y0,x1,y1,w,l,net]of PCB.tracks){const v=bucket(net,l).v,z=Z[l],a=Math.atan2(y1-y0,x1-x0),r=w/2,dx=-Math.sin(a)*r,dy=Math.cos(a)*r;
  v.push(x0+dx,y0+dy,z,x0-dx,y0-dy,z,x1-dx,y1-dy,z,x0+dx,y0+dy,z,x1-dx,y1-dy,z,x1+dx,y1+dy,z);disc(v,x0,y0,z,r,a+Math.PI/2,a+Math.PI*1.5,8);disc(v,x1,y1,z,r,a-Math.PI/2,a+Math.PI/2,8)}
 const wires=Object.values(cu).map(b=>{const g=new THREE.BufferGeometry();g.setAttribute('position',new THREE.Float32BufferAttribute(b.v,3));const m=new THREE.Mesh(g,flat(COL[b.l]));m.userData=b;m.renderOrder=3;scene.add(m);return m});
 // ground pour
 const pour=PCB.zones.map(z=>{const sg=z.polys.map(p=>new THREE.Shape(p.map(q=>new THREE.Vector2(...q))));const m=new THREE.Mesh(new THREE.ShapeGeometry(sg,1),flat('#2f8f63',{transparent:true,opacity:.55,depthWrite:false}));m.position.z=z.l=='F'?TH+.015:-.015;m.userData={l:z.l};m.renderOrder=2;scene.add(m);return m});
 // vias
 const viaG=new THREE.CylinderGeometry(.3,.3,TH+.12,14);viaG.rotateX(Math.PI/2);const vias={};
 for(const[x,y,,,net]of PCB.vias){const g=/^GND$/.test(net)?'GND':net;(vias[g]=vias[g]||[]).push([x,y])}
 const viaM=Object.entries(vias).map(([net,l])=>{const m=new THREE.InstancedMesh(viaG,flat('#8f9ab8'),l.length),q=new THREE.Matrix4();l.forEach(([x,y],i)=>m.setMatrixAt(i,q.makeTranslation(x,y,TH/2)));m.userData={net};m.renderOrder=3;scene.add(m);return m});
 // pads
 const cache={};
 const padShape=p=>{const[w,h]=p.s,s=new THREE.Shape(),r=p.sh==0?w/2:p.sh==2?Math.min(w,h)/2:p.sh==4?Math.min(w,h)*.22:0;
  if(p.sh==0)s.absarc(0,0,r,0,Math.PI*2);else if(r>0){const x=w/2,y=h/2;s.moveTo(-x+r,-y);s.lineTo(x-r,-y);s.absarc(x-r,-y+r,r,-Math.PI/2,0);s.lineTo(x,y-r);s.absarc(x-r,y-r,r,0,Math.PI/2);s.lineTo(-x+r,y);s.absarc(-x+r,y-r,r,Math.PI/2,Math.PI);s.lineTo(-x,-y+r);s.absarc(-x+r,-y+r,r,Math.PI,Math.PI*1.5)}
  else{s.moveTo(-w/2,-h/2);s.lineTo(w/2,-h/2);s.lineTo(w/2,h/2);s.lineTo(-w/2,h/2)}
  if(p.d){const q=new THREE.Path();q.absarc(0,0,p.d/2,0,Math.PI*2,true);s.holes.push(q)}return s};
 for(const p of pads){const k=[p.s,p.sh,p.d,p.l].join();if(!cache[k]){const g=new THREE.ShapeGeometry(padShape(p),8),v=[],P=g.attributes.position,I=g.index.array;
   for(const l of p.l)for(const i of I)v.push(P.getX(i),P.getY(i),l=='F'?TH+.07:-.07);
   if(p.d){const c=new THREE.CylinderGeometry(p.d/2,p.d/2,TH+.14,18,1,true).toNonIndexed();c.rotateX(Math.PI/2);c.translate(0,0,TH/2);v.push(...c.attributes.position.array)}
   cache[k]=new THREE.BufferGeometry();cache[k].setAttribute('position',new THREE.Float32BufferAttribute(v,3))}
  const m=new THREE.Mesh(cache[k],flat('#c9a227'));m.position.set(...p.p,0);m.rotation.z=p.a*Math.PI/180;m.renderOrder=4;p.m=m;scene.add(m)}
 // part bodies
 const bytes=s=>Uint8Array.from(atob(s),c=>c.charCodeAt(0)).buffer,bodies=new THREE.Group();bodies.visible=false;scene.add(bodies);
 for(const q of PCB.parts){const g=new THREE.BufferGeometry();g.setAttribute('position',new THREE.BufferAttribute(Float32Array.from(new Int16Array(bytes(q.v)),x=>x/100),3));g.setIndex(new THREE.BufferAttribute(new Uint16Array(bytes(q.f)),1));const n=g.toNonIndexed();n.computeVertexNormals();
  const m=new THREE.Mesh(n,new THREE.MeshLambertMaterial({color:new THREE.Color(...q.c),side:THREE.DoubleSide}));m.renderOrder=7;bodies.add(m)}
 // ring around the pressed pin
 const ring=new THREE.Mesh(new THREE.RingGeometry(1,1.28,40),flat('#ffffff',{depthTest:false}));ring.material.transparent=true;ring.renderOrder=9;ring.visible=false;scene.add(ring);

 draw=()=>{const on=selNet,mate=on&&partner(on),lay={F:$('oF').checked,B:$('oB').checked},hit=n=>n==on||(mate&&n==mate);
  for(const m of wires){const{net,l}=m.userData,h=on&&hit(net);m.visible=lay[l];m.material.color.set(h?(net==on?HOT[l]:'#ff9be0'):COL[l]);m.material.transparent=!!on;m.material.opacity=on&&!h?.22:1;m.material.depthTest=!h;m.renderOrder=h?5:3;m.position.z=h?(l=='F'?.02:-.02):0}
  for(const m of pour){const g=on=='GND';m.visible=($('oG').checked||g)&&lay[m.userData.l];m.material.color.set(g?'#ffd23e':'#2f8f63');m.material.opacity=g?.42:.5}
  for(const m of viaM){const n=m.userData.net,h=on&&hit(n);m.visible=n!='GND'||$('oG').checked||on=='GND';m.material.color.set(h?'#ffd23e':'#8f9ab8');m.material.transparent=!!on&&!h;m.material.opacity=on&&!h?.25:1}
  for(const p of pads){const h=on&&hit(p.net);p.m.material.color.set(p==sel?'#ffffff':h?(p.net==on?'#ffd23e':'#ff9be0'):p.net?'#c9a227':'#7d7657');p.m.material.transparent=!!on;p.m.material.opacity=on&&!h?.35:1;p.m.material.depthTest=!h;p.m.renderOrder=h?6:4}
  bodies.visible=$('oP').checked;ring.visible=!!sel;if(sel){const r=Math.max(...sel.s)/2+.35;ring.scale.set(r,r,1)}dirty=true};
 S.scr=p=>scr(p);
 const VIEW=[['3D',[26,-78,122],[50,33,0]],['Față',[50,34.9,150],[50,35,0]],['Spate',[50,35.1,-150],[50,35,0]]];let cur=0;
 $('views').innerHTML=VIEW.map((v,i)=>`<button id="v${i}">${v[0]}</button>`).join('');
 const place=(i,now)=>{cur=i;VIEW.forEach((v,k)=>$('v'+k).setAttribute('aria-pressed',k==i));const f=Math.max(1,1.42/cam.aspect),t=new THREE.Vector3(...VIEW[i][2]),p=new THREE.Vector3(...VIEW[i][1]).sub(t).multiplyScalar(f).add(t);
  if(now||i==2||cam.position.z<0){cam.position.copy(p);ctl.target.copy(t);go=null}else go={k:0,a:cam.position.clone(),b:ctl.target.clone(),p,t};dirty=true};
 VIEW.forEach((v,i)=>$('v'+i).onclick=()=>place(i));
 const v3=new THREE.Vector3(),scr=p=>{v3.set(p.p[0],p.p[1],cam.position.z>0&&p.l.includes('F')||!p.l.includes('B')?TH:0).project(cam);return[(v3.x+1)/2*stage.clientWidth,(1-v3.y)/2*stage.clientHeight]};
 const near=(x,y,max)=>{let b=null,d=max;for(const p of pads){const[a,c]=scr(p);let q=Math.hypot(a-x,c-y);if(!p.l.includes(cam.position.z>0?'F':'B'))q+=8;if(q<d){d=q;b=p}}return b};
 const ray=new THREE.Raycaster(),pos=e=>{const r=stage.getBoundingClientRect();return[e.clientX-r.left,e.clientY-r.top]};
 const trace=(x,y)=>{ray.setFromCamera({x:x/stage.clientWidth*2-1,y:1-y/stage.clientHeight*2},cam);const h=ray.intersectObjects(wires.filter(m=>m.visible))[0];return h&&h.object.userData.net};
 let dn=null,hov=null;
 ren.domElement.addEventListener('pointerdown',e=>dn=pos(e));
 ren.domElement.addEventListener('pointerup',e=>{const[x,y]=pos(e);if(!dn||Math.hypot(x-dn[0],y-dn[1])>6){dn=null;return}dn=null;const p=near(x,y,e.pointerType=='touch'?24:14);if(p)pick(p);else{const n=trace(x,y);n?pick(null,n):pick(null,null)}});
 ren.domElement.addEventListener('pointermove',e=>{if(e.pointerType=='touch'||e.buttons)return;const p=near(...pos(e),12);if(p!=hov){hov=p;ren.domElement.style.cursor=p?'pointer':'';dirty=true}});
 ren.domElement.addEventListener('pointerleave',()=>{hov=null;dirty=true});
 const loop=()=>{requestAnimationFrame(loop);if(go){go.k=Math.min(1,go.k+(calm?1:.05));const e=1-(1-go.k)**3;cam.position.lerpVectors(go.a,go.p,e);ctl.target.lerpVectors(go.b,go.t,e);if(go.k==1)go=null;dirty=true}
  ctl.update();if(!dirty)return;dirty=false;const up=cam.position.z>0;silk.visible=up;if(sel)ring.position.set(...sel.p,up?TH+.15:-.15);ren.render(scene,cam);
  const t=$('tip'),p=hov||sel;t.hidden=!p;if(p){const[x,y]=scr(p),s=label(p);if(t.textContent!=s)t.textContent=s;t.className=p==sel?'':'soft';const w=t.offsetWidth;t.style.transform=`translate(${Math.max(6,Math.min(stage.clientWidth-w-6,x+14))}px,${Math.max(6,y-36)}px)`}};
 let once=0;const size=()=>{const w=stage.clientWidth,h=stage.clientHeight;ren.setSize(w,h);cam.aspect=w/h;cam.updateProjectionMatrix();if(!once++||go)place(cur,true);dirty=true};
 const ro=new ResizeObserver(size);ro.observe(stage);['oF','oB','oG','oP'].forEach(i=>$(i).onchange=()=>draw());
 S.place=place;S.side=()=>cam.position.z>0?'F':'B';$('msg').remove();size();loop();
}catch(e){$('msg').textContent='Browserul acesta nu poate afișa placa în 3D. Lista de verificare funcționează și fără ea.';console.error(e)}

const chip=p=>`<button data-k="${key(p)}">${/^J1[1-8]$/.test(p.r)?label(p):/^TP/.test(p.r)?'Punct de lipit '+p.r:p.r+' pin '+p.n}<br><small>${what(p)}</small></button>`;
const rank=p=>/^J\d/.test(p.r)?0:/^X/.test(p.r)?1:/^JP14|^[CDR]\d/.test(p.r)?2:/^(RS|JS)/.test(p.r)?3:/^TP/.test(p.r)?5:4;
function info(){const n=selNet;
 if(!sel&&!n){$('info').innerHTML='<h2>Apasă pe un pin</h2><p>Se aprinde tot traseul lui, iar aici apar semnalul și toți pinii legați de el. Merge și dacă apeși pe un traseu.</p><p class="dim">Rotești cu butonul stâng, muți cu butonul drept, apropii cu rotița.</p>';return}
 const P=(nets[n]||[]),T=PCB.tracks.filter(t=>t[6]==n),V=n?PCB.vias.filter(v=>v[4]==n).length:0,len=T.reduce((s,t)=>s+Math.hypot(t[2]-t[0],t[3]-t[1]),0),w=[...new Set(T.map(t=>t[4]))].map(x=>String(x).replace('.',',')).join(' și '),L=[...new Set(T.map(t=>t[5]))].sort().reverse().map(l=>l=='F'?'față':'spate').join(' și ');
 const base=PAIR[n]||n,sg=POW[n]?POW[n]:SIG[base]?[base+(n==base?', partea Arduino':', partea mufei'),SIG[base][0].toUpperCase()+SIG[base].slice(1)+'.']:/^PULL/.test(n)?['Rezistență spre + sau −','Leagă rezistența RP'+n.slice(4)+' de puntea JP'+n.slice(4)+'. Nefolosit până nu le lipești.']:['Nelegat','Gaură liberă. Nu e legată de nimic, o folosești cum vrei.'];
 let h=`<h2>${sel?label(sel):'Traseu '+sg[0]}</h2>`;
 if(sel)h+=`<p>${what(sel)}${/^(TP)/.test(sel.r)?'':' ('+sel.r+')'}</p>`;
 if(sel&&note(sel))h+=`<p><strong>${note(sel)}</strong></p>`;
 h+=`<table><tr><td>Semnal</td><td>${sg[0]}</td></tr><tr><td>Rol</td><td>${sg[1]}</td></tr>`;
 if(T.length)h+=`<tr><td>Traseu</td><td>${w} mm lățime, ${Math.round(len)} mm în total, pe ${L}${V?', '+V+(V==1?' trecere':' treceri')+' între fețe':''}</td></tr>`;
 if(n=='GND')h+='<tr><td>Cupru</td><td>suprafață plină pe ambele fețe</td></tr>';
 if(sel&&sel.d)h+=`<tr><td>Gaură</td><td>${String(sel.d).replace('.',',')} mm</td></tr>`;h+='</table>';
 const o=P.filter(p=>p!=sel).sort((a,b)=>rank(a)-rank(b));
 if(n&&o.length)h+=`<h3>Legat direct cu ${o.length} ${o.length==1?'pin':'pini'}</h3><div class="chips">${o.map(chip).join('')}</div>`;
 const m=partner(n);if(m&&nets[m]){const a=nets[n].find(p=>/^(JS)/.test(p.r))||nets[n].find(p=>/^RS/.test(p.r)),q=nets[m].filter(p=>rank(p)<2||/^TP1[4-7]$/.test(p.r)).sort((x,y)=>rank(x)-rank(y));
  h+=`<h3>Continuă ${/^JS/.test(a.r)?'prin puntea '+a.r:'prin rezistența '+a.r} (roz)</h3><div class="chips">${q.map(chip).join('')}</div>`}
 $('info').innerHTML=h+'<button id="clear">Arată toate traseele</button>';$('clear').onclick=()=>pick(null,null)}
function pick(p,n){if(p&&p==sel){p=null;n=null}sel=p;selNet=p?p.net||null:n||null;info();draw();const a=document.querySelector('aside');if(a.scrollHeight>a.clientHeight+4)a.scrollTop=0}
document.querySelector('aside').addEventListener('click',e=>{const b=e.target.closest('[data-k]');if(b){sel=null;pick(by[b.dataset.k]);if(innerWidth<=860)$('stage').scrollIntoView({block:'start'})}});
info();draw();
window.pcb3d={at:k=>S.scr(by[k]),pick:k=>{sel=null;pick(by[k])},place:S.place,opt:(i,v)=>{$(i).checked=v;draw()},good,all};
}
