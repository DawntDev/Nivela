import numpy as np,glob,os,sys
H=[5,10,15,30,45,60,90,120];N=4+7*8
P={os.path.basename(f)[:-4]:np.fromfile(f).reshape(-1,N) for f in sorted(glob.glob(sys.argv[1]+"/*.f64"))}
NEW=[p for p in P if p[0] in "BT"];UOM=[p for p in P if p[0]=="U"]
c=lambda h:4+7*H.index(h)
def val(d,h,m):
    k=c(h);y=d[:,k]
    return y,(d[:,1] if m=="ult" else d[:,k+1] if m=="g30" else d[:,k+4]),(None if m=="ult" else d[:,k+2:k+4] if m=="g30" else d[:,k+5:k+7])
def zoneAB(y,p):  # Clarke: A y B
    A=((y<=70)&(p<=70))|(np.abs(p-y)<=.2*y)
    E=((y>=180)&(p<=70))|((y<=70)&(p>=180))
    C=((y>=70)&(y<=290)&(p>=y+110))|((y>=130)&(y<=180)&(p<=7/5*y-182))
    D=((y>=240)&(p>=70)&(p<=180))|((y<=175/3)&(p<=180)&(p>=70))|((y>=175/3)&(y<=70)&(p>=6/5*y))
    return A,A|~(E|C|D)
def kp(d,h,m,mask=None):
    y,p,b=val(d,h,m);o=np.isfinite(y)&np.isfinite(p)&np.isfinite(d[:,c(h)+4])
    if mask is not None:o&=mask(d)
    if o.sum()<50:return None
    y,p=y[o],p[o];e=p-y;A,AB=zoneAB(y,p)
    cov=np.nan if b is None else np.mean((y>=b[o,0])&(y<=b[o,1]))*100
    half=np.nan if b is None else np.mean(b[o,1]-b[o,0])/2
    return np.array([np.sqrt((e**2).mean()),np.abs(e).mean(),np.median(np.abs(e)),(np.abs(e)/y).mean()*100,e.mean(),np.mean(np.where(y<100,np.abs(e)<=20,np.abs(e)<=.2*y))*100,A.mean()*100,AB.mean()*100,cov,half,o.sum(),1-(e**2).sum()/((y-y.mean())**2).sum()])
def tab(ids,title,hs=H,mask=None):
    print(f"\n## {title}: {len(ids)} personas");print("min mod   RMSE  MAE  medn MARD%  sesgo 20/20% ClkA% ClkAB% marg% ±marg      n    R2")
    for h in hs:
        for m in ("ult","g30","g120"):
            if m=="g30" and h>30:continue
            R=[k for k in (kp(P[i],h,m,mask) for i in ids) if k is not None]
            if not R:continue
            R=np.array(R);v=R.mean(0);print(f"{h:3} {m:5}"+"%5.1f %5.1f %5.1f %5.1f %6.1f %5.1f %5.1f %6.1f %5.1f %5.1f"%tuple(v[:10]),int(R[:,10].sum()),"%.2f"%v[11],f"({len(R)}p)")
tab(NEW,"NUEVAS BrisT1D+T1GDUJA (ningún modelo se ajustó con ellas)");tab(UOM,"T1D-UOM (ya se usó para ajustar)");tab(list(P),"TODAS")
rng=np.random.default_rng(1)
def cmp(ids,h,a,b,mask=None):
    x=[(kp(P[i],h,a,mask),kp(P[i],h,b,mask)) for i in ids];x=[(u[0],v[0]) for u,v in x if u is not None and v is not None]
    d=np.array([u-v for u,v in x]);bs=d[rng.integers(0,len(d),(4000,len(d)))].mean(1)
    return f"{h:3} {b} frente a {a}: {d.mean():+.2f} mg/dL (IC95 {np.percentile(bs,2.5):+.2f}..{np.percentile(bs,97.5):+.2f}), mejor en {(d>0).sum()} de {len(d)}; peor persona {d.min():+.2f}"
print("\n## comparación por persona, nuevas (+ = mejora)")
for h in (15,30):print(cmp(NEW,h,"ult","g30"));print(cmp(NEW,h,"g30","g120"))
for h in (30,45,60,90,120):print(cmp(NEW,h,"ult","g120"))
rate=lambda d:(d[:,1]-d[:,3])/15
M={"estable (<1/min)":lambda d:np.abs(rate(d))<1,"subiendo (>=1)":lambda d:rate(d)>=1,"bajando (<=-1)":lambda d:rate(d)<=-1,"subiendo rápido (>=2)":lambda d:rate(d)>=2,"bajando rápido (<=-2)":lambda d:rate(d)<=-2,
 "ahora <70":lambda d:d[:,1]<70,"ahora 70-180":lambda d:(d[:,1]>=70)&(d[:,1]<=180),"ahora >180":lambda d:d[:,1]>180,
 "noche 0-6":lambda d:(d[:,0]/36e5%24)<6,"dia 6-24":lambda d:(d[:,0]/36e5%24)>=6,
 "historial <3 días":lambda d:d[:,2]<3,"historial 3-7":lambda d:(d[:,2]>=3)&(d[:,2]<7),"historial 7-14":lambda d:(d[:,2]>=7)&(d[:,2]<14),"historial 14-30":lambda d:(d[:,2]>=14)&(d[:,2]<30),"historial >=30":lambda d:d[:,2]>=30}
print("\n## RMSE por situación, nuevas: 30min ult g30 g120 | 60min ult g120 | sesgo 30 g30 g120 | sesgo 60 g120")
for n,f in M.items():
    r=[]
    for h,m,j in ((30,"ult",0),(30,"g30",0),(30,"g120",0),(60,"ult",0),(60,"g120",0),(30,"g30",4),(30,"g120",4),(60,"g120",4)):
        R=[k[j] for k in (kp(P[i],h,m,f) for i in NEW) if k is not None];r.append(np.mean(R) if R else np.nan)
    print(f"{n:24}"+" ".join("%6.1f"%v for v in r),f"({len(R)}p)")
print("\n## cruces, nuevas (todas las lecturas juntas): de >=70 a <70, y de <=180 a >180")
D=np.concatenate([P[i] for i in NEW])
for name,a,b in (("baja <70",lambda g:g>=70,lambda v:v<70),("alta >180",lambda g:g<=180,lambda v:v>180)):
    for h,m in ((30,"g30"),(30,"g120"),(60,"g120")):
        y,p,_=val(D,h,m);o=np.isfinite(y)&np.isfinite(p)&a(D[:,1]);t=b(y[o]);q=b(p[o])
        print(f"{name} {h} {m}: pasa {t.mean():.1%} | la línea lo ve {q[t].mean():.0%} | cuando lo dice acierta {t[q].mean():.0%} | sesgo si pasa {(p[o]-y[o])[t].mean():+.1f} | n={o.sum()}")
print("\n## por persona a 30 (ult g30 g120) y 60 (ult g120)")
for i in P:print(i,*["%.1f"%kp(P[i],h,m)[0] for h,m in ((30,"ult"),(30,"g30"),(30,"g120"),(60,"ult"),(60,"g120"))])
