import sys;sys.path.insert(0,sys.argv[3])
import numpy as np,glob,os
H=[5,10,15,30,45,60,90,120];M=["old","g30","g120","el30"];N=4+13*8
D={os.path.basename(f)[:-4]:np.fromfile(f).reshape(-1,N) for f in sorted(glob.glob(sys.argv[1]+"/*.f64"))}
NEW=[p for p in D if p[0] in "B" or p=="T1G"];UOM=[p for p in D if p[0]=="U"];ALL=NEW+UOM
k0=lambda h:4+13*H.index(h)
def g(d,h,m):
    k=k0(h);y=d[:,k]
    if m=="rep":return y,d[:,1],None,None
    j=k+1+3*M.index(m);return y,d[:,j],d[:,j+1],d[:,j+2]
def st(d,h,m,f=None):
    y,p,lo,hi=g(d,h,m);o=np.isfinite(y)&np.isfinite(p)&np.isfinite(g(d,h,"g120")[1])
    if f is not None:o&=f(d)
    if o.sum()<30:return None
    e=(p-y)[o];return [np.sqrt((e**2).mean()),np.abs(e).mean(),e.mean(),np.mean(np.where(y[o]<100,np.abs(e)<=20,np.abs(e)<=.2*y[o]))*100,np.nan if lo is None else ((y>=lo)&(y<=hi))[o].mean()*100,np.nan if lo is None else ((hi-lo)/2)[o].mean()]
def av(ids,h,m,f=None):
    R=[r for r in (st(D[i],h,m,f) for i in ids) if r];return np.array(R).mean(0),np.array(R)
for n,ids in (("NUEVAS",NEW),("UOM",UOM),("TODAS",ALL),("TU",["TU"])):
    print("\n##",n,len(ids),"  rmse mae sesgo 20/20 margen ancho")
    for h in H:
        for m in ["rep"]+M:
            if h>30 and m in("old","g30","el30"):continue
            print(h,f"{m:5}"," ".join("%6.1f"%v for v in av(ids,h,m)[0]),end="")
            if m=="g30":a=av(ids,h,"old")[1][:,0];b=av(ids,h,"g30")[1][:,0];print("  mejor que antes",(b<a).sum(),"/",len(a),"peor %+.2f"%(b-a).max(),end="")
            print()
rate=lambda d:(d[:,1]-d[:,3])/15
F={"estable":lambda d:np.abs(rate(d))<1,"sube>=1":lambda d:rate(d)>=1,"baja<=-1":lambda d:rate(d)<=-1,"sube>=2":lambda d:rate(d)>=2,"baja<=-2":lambda d:rate(d)<=-2,"<70":lambda d:d[:,1]<70,"70-180":lambda d:(d[:,1]>=70)&(d[:,1]<=180),">180":lambda d:d[:,1]>180,"noche 0-6":lambda d:(d[:,0]/36e5%24)<6,"dia":lambda d:(d[:,0]/36e5%24)>=6}
print("\n## situaciones, NUEVAS, 30 min: rep old g30 g120 | 60: rep g120  (TODAS en 2a linea)")
for n,f in F.items():
    for ids in (NEW,ALL):print(f"{n:10}"," ".join("%6.1f"%av(ids,h,m,f)[0][0] for h,m in ((30,"rep"),(30,"old"),(30,"g30"),(30,"g120"),(60,"rep"),(60,"g120"))))
X=np.concatenate([D[i] for i in NEW])
for h in (30,):
    for m in M:
        y,p,_,_=g(X,h,m);o=np.isfinite(y)&np.isfinite(p)&(X[:,1]>=70);t=y[o]<70;q=p[o]<70
        print("cruza 70",m,"ve %.0f%% acierta %.0f%% sesgo si acaba<70 %+.1f"%(100*q[t].mean(),100*t[q].mean(),(p-y)[o][t].mean()))
# paridad con el ajuste de Python
