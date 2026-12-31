"""Reads the KiCad board + schematic, works out from the copper shapes alone what touches what,
and compares that with the net names and the schematic. Writes result.json (geometry + checks)."""
import math,json,collections
from sexp import load,subs,sub,nums
K='../SmartTV_PCB/KiCad/SmartTV_PCB.'
b=load(K+'kicad_pcb'); s=load(K+'kicad_sch')
def rot(x,y,a): a=math.radians(a); c,t=math.cos(a),math.sin(a); return x*c+y*t,-x*t+y*c
def at(n): v=nums(sub(n,'at')); return v[0],v[1],(v[2] if len(v)>2 else 0)
# shape = (points, radius, closed)
def rrect(w,h,r): return [(-w/2+r,-h/2+r),(w/2-r,-h/2+r),(w/2-r,h/2-r),(-w/2+r,h/2-r)],r,True
def padshapes(p,fx,fy):
    x,y,a=at(p); fa=p_fa
    px,py=rot(x,y,fa); cx,cy=fx+px,fy+py
    w,h=nums(sub(p,'size')); k=p[3]
    if k=='circle': L=[([(0,0)],w/2,False)]
    elif k=='oval': d=abs(w-h)/2; r=min(w,h)/2; L=[([(-d,0),(d,0)] if w>h else [(0,-d),(0,d)],r,False)]
    elif k=='roundrect': L=[rrect(w,h,min(w,h)*float(sub(p,'roundrect_rratio')[1]))]
    elif k=='rect': L=[rrect(w,h,0)]
    else:
        L=[rrect(w,h,0)]
        for q in sub(p,'primitives')[1:]:
            if q[0]=='gr_circle':
                c,e=nums(sub(q,'center')),nums(sub(q,'end')); L.append(([tuple(c)],math.dist(c,e)+nums(sub(q,'width'))[0]/2,False))
            elif q[0]=='gr_poly': L.append(([tuple(nums(v)) for v in subs(sub(q,'pts'),'xy')],0,True))
            else: raise SystemExit('primitive '+q[0])
    return cx,cy,a,[([(cx+u,cy+v) for u,v in (rot(X,Y,a) for X,Y in P)],r,c) for P,r,c in L]
def segd(p,q,a,b):
    def pd(p,a,b):
        dx,dy=b[0]-a[0],b[1]-a[1]; l=dx*dx+dy*dy
        t=0 if l==0 else max(0,min(1,((p[0]-a[0])*dx+(p[1]-a[1])*dy)/l)); return math.hypot(p[0]-a[0]-t*dx,p[1]-a[1]-t*dy)
    o=lambda a,b,c:(b[0]-a[0])*(c[1]-a[1])-(b[1]-a[1])*(c[0]-a[0])
    if o(p,q,a)*o(p,q,b)<0 and o(a,b,p)*o(a,b,q)<0: return 0
    return min(pd(p,a,b),pd(q,a,b),pd(a,p,q),pd(b,p,q))
def segs(S):
    P,r,c=S
    if len(P)==1: return [(P[0],P[0])]
    return list(zip(P,P[1:]))+([(P[-1],P[0])] if c else [])
def inside(p,P):
    n=False; x,y=p
    for (x1,y1),(x2,y2) in zip(P,P[1:]+P[:1]):
        if (y1>y)!=(y2>y) and x<(x2-x1)*(y-y1)/(y2-y1)+x1: n=not n
    return n
def bb(S): P,r,_=S; X=[p[0] for p in P];Y=[p[1] for p in P]; return min(X)-r,min(Y)-r,max(X)+r,max(Y)+r
def dist(A,B,lim):
    if A[2] and inside(B[0][0],A[0]) or B[2] and inside(A[0][0],B[0]): return 0
    r=A[1]+B[1]; x0,y0,x1,y1=bb(A); m=lim+1; a=segs(A)
    x0-=lim;y0-=lim;x1+=lim;y1+=lim
    for u,v in segs(B):
        if max(u[0],v[0])+B[1]<x0 or min(u[0],v[0])-B[1]>x1 or max(u[1],v[1])+B[1]<y0 or min(u[1],v[1])-B[1]>y1: continue
        for p,q in a: m=min(m,segd(p,q,u,v)-r)
    return max(0,m)
items=[]  # dict(kind,net,layers,shapes,label)
netname={n[1]:n[2] for n in subs(b,'net')}
fps=[];pads=[];silk=[]
def poly(q): return [tuple(nums(v)) for v in subs(sub(q,'pts'),'xy')]
def gfx(q,T,layer):
    k=q[0].split('_')[1]; w=sub(sub(q,'stroke'),'width') if sub(q,'stroke') else None; w=nums(w)[0] if w else .12
    P=lambda n:T(*nums(sub(q,n))[:2])
    if k=='line': return [P('start'),P('end')],w,0
    if k=='rect': a,c=nums(sub(q,'start')),nums(sub(q,'end')); return [T(*v) for v in [(a[0],a[1]),(c[0],a[1]),(c[0],c[1]),(a[0],c[1]),(a[0],a[1])]],w,0
    if k=='circle':
        c,e=nums(sub(q,'center')),nums(sub(q,'end')); r=math.dist(c,e); return [T(c[0]+r*math.cos(i*math.pi/24),c[1]+r*math.sin(i*math.pi/24)) for i in range(49)],w,0
    if k=='arc':
        (x1,y1),(x2,y2),(x3,y3)=P('start'),P('mid'),P('end'); d=2*(x1*(y2-y3)+x2*(y3-y1)+x3*(y1-y2))
        ux=((x1*x1+y1*y1)*(y2-y3)+(x2*x2+y2*y2)*(y3-y1)+(x3*x3+y3*y3)*(y1-y2))/d; uy=((x1*x1+y1*y1)*(x3-x2)+(x2*x2+y2*y2)*(x1-x3)+(x3*x3+y3*y3)*(x2-x1))/d
        r=math.hypot(x1-ux,y1-uy); A=[math.atan2(y-uy,x-ux) for x,y in ((x1,y1),(x2,y2),(x3,y3))]
        sw=(A[2]-A[0])%(2*math.pi); 
        if (A[1]-A[0])%(2*math.pi)>sw: sw-=2*math.pi
        return [(ux+r*math.cos(A[0]+sw*i/16),uy+r*math.sin(A[0]+sw*i/16)) for i in range(17)],w,0
    if k=='poly': return [T(*v) for v in poly(q)],w,1
ties=[]
for f in subs(b,'footprint'):
    P={x[1]:x[2] for x in subs(f,'property')}; fx,fy,p_fa=at(f); L=sub(f,'layer')[1]
    fps.append(dict(ref=P['Reference'],val=P['Value'],fp=f[1].split(':')[-1],x=fx,y=fy,a=p_fa,layer=L))
    T=lambda x,y:tuple(v+o for v,o in zip(rot(x,y,p_fa),(fx,fy)))
    for q in f:
        if isinstance(q,list) and q[0].startswith('fp_') and q[0]!='fp_text':
            l=sub(q,'layer')[1]
            if l in('F.SilkS','B.SilkS'): g=gfx(q,T,l); silk.append(dict(l=l[0],p=g[0],w=g[1],f=g[2]))
            if l.endswith('.Cu'): ties.append((P['Reference'],l,gfx(q,T,l)))
    for p in subs(f,'pad'):
        cx,cy,a,S=padshapes(p,fx,fy); lay=sub(p,'layers')[1:]; ls=[c for c in('F','B') if '*.Cu' in lay or c+'.Cu' in lay]
        n=sub(p,'net'); d=sub(p,'drill'); 
        if p[2]=='np_thru_hole': pads.append(dict(ref=P['Reference'],pin='',x=cx,y=cy,drill=float(d[1]),np=1)); continue
        o=dict(ref=P['Reference'],pin=p[1],x=cx,y=cy,a=a,w=nums(sub(p,'size'))[0],h=nums(sub(p,'size'))[1],shape=p[3],drill=float(d[1]) if d else 0,net=n[2] if n else '',ls=ls,np=0,S=S)
        pads.append(o); items.append(dict(k='pad',net=o['net'],ls=ls,S=S,o=o,label=o['ref']+'.'+o['pin']))
tracks=[];vias=[]
for t in subs(b,'segment'):
    a,c=nums(sub(t,'start')),nums(sub(t,'end')); w=nums(sub(t,'width'))[0]; l=sub(t,'layer')[1][0]; n=netname[sub(t,'net')[1]]
    o=dict(a=a,b=c,w=w,l=l,net=n); tracks.append(o); items.append(dict(k='track',net=n,ls=[l],S=[([tuple(a),tuple(c)],w/2,False)],o=o,label=f'{n} track {l} {a}'))
for v in subs(b,'via'):
    x,y=nums(sub(v,'at')); d=nums(sub(v,'size'))[0]; n=netname[sub(v,'net')[1]]
    o=dict(x=x,y=y,d=d,drill=nums(sub(v,'drill'))[0],net=n); vias.append(o); items.append(dict(k='via',net=n,ls=['F','B'],S=[([(x,y)],d/2,False)],o=o,label=f'via {n} {x},{y}'))
zones=[]
for z in subs(b,'zone'):
    for q in subs(z,'filled_polygon'):
        p=poly(q); l=sub(q,'layer')[1][0]; o=dict(l=l,p=p,net=sub(z,'net_name')[1]); zones.append(o); items.append(dict(k='zone',net=o['net'],ls=[l],S=[(p,0,True)],o=o,label=f'zone {l} {len(p)}'))
par=list(range(len(items)))
def fd(i):
    while par[i]!=i: par[i]=par[par[i]]; i=par[i]
    return i
gap={};LIM=.6
B=[[bb(S) for S in i['S']] for i in items]
for i,A in enumerate(items):
    for j in range(i):
        C=items[j]; cl=set(A['ls'])&set(C['ls'])
        if not cl: continue
        m=9
        for S,p in zip(A['S'],B[i]):
            for U,q in zip(C['S'],B[j]):
                if p[0]-LIM>q[2] or q[0]-LIM>p[2] or p[1]-LIM>q[3] or q[1]-LIM>p[3]: continue
                m=min(m,dist(S,U,LIM) if len(S[0])<len(U[0]) else dist(U,S,LIM))
        if m<=1e-4: par[fd(i)]=fd(j)
        elif m<LIM and A['net']!=C['net']: gap[(j,i)]=m
cl=collections.defaultdict(list)
for i in range(len(items)): cl[fd(i)].append(i)
R={}
R['shorts']=[sorted({items[i]['net'] or 'NC:'+items[i]['label'] for i in c}) for c in cl.values() if len({items[i]['net'] or items[i]['label'] for i in c})>1]
bynet=collections.defaultdict(list)
for c in cl.values():
    bynet[items[c[0]]['net']].append([items[i]['label'] for i in c if items[i]['k']=='pad'] or [items[i]['label'] for i in c])
R['opens']={n:c for n,c in bynet.items() if n and len(c)>1}
g=sorted(gap.items(),key=lambda t:t[1]); R['gaps']=[(round(d,3),items[i]['label'],items[j]['label'],items[i]['net'],items[j]['net']) for (i,j),d in g[:12]]
# schematic: global labels sit exactly on pin ends
lib={x[1]:x for x in subs(sub(s,'lib_symbols'),'symbol')}
lab=collections.defaultdict(set)
for l in subs(s,'global_label'): x,y,_=at(l); lab[round(x,2),round(y,2)].add(l[1])
sch={};nolab=[];info={}
for y in subs(s,'symbol'):
    P={x[1]:x[2] for x in subs(y,'property')}; ref=P['Reference']; X,Y,A=at(y); mir=sub(y,'mirror'); info[ref]=dict(val=P['Value'],dnp=sub(y,'dnp')[1],bom=sub(y,'in_bom')[1])
    for u in subs(lib[sub(y,'lib_id')[1]],'symbol'):
        for p in subs(u,'pin'):
            px,py,_=at(p); 
            px,py=px,-py
            px,py=rot(px,py,A)
            if mir: 
                if mir[1]=='x': py=-py
                else: px=-px
            q=lab.get((round(X+px,2),round(Y+py,2))); n=sub(p,'number')[1]
            if q: sch[f'{ref}.{n}']='/'.join(sorted(q))
            else: nolab.append(f'{ref}.{n}')
pcb={p['ref']+'.'+p['pin']:p['net'] for p in pads if not p['np']}
R['sch_pins']=len(sch); R['nolabel']=nolab
R['sch_mismatch']=[(k,v,pcb.get(k)) for k,v in sch.items() if pcb.get(k)!=v]
R['pcb_only']=sorted(k for k,v in pcb.items() if k not in sch and v)
R['ties']=[(r,l) for r,l,_ in ties]
R['ring']=sorted((round((min(p['w'],p['h'])-p['drill'])/2,3),p['ref']) for p in pads if not p['np'] and p['drill'])[:2]
R['edge']=round(min(min(x0-50,y0-50,150-x1,120-y1) for bbs in B for x0,y0,x1,y1 in bbs),3)
ww=collections.defaultdict(collections.Counter)
for t in tracks: ww[t['net']][t['w']]+=1
R['widths']={k:dict(v) for k,v in ww.items()}
if __name__=='__main__':
    for k,v in R.items(): print(k,':',v)
    print({k:v for k,v in info.items()})
    for t in subs(b,'gr_text'): print(t[1],at(t),sub(t,'layer')[1],end=' | ')
    print(collections.Counter(sub(q,'layer')[1] for k in('gr_poly','gr_circle','gr_line') for q in subs(b,k)))
    for t in subs(s,'text'): print(t[1])
