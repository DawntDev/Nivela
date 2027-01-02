import sys;sys.path.insert(0,sys.argv[3]);import io,contextlib
with contextlib.redirect_stdout(io.StringIO()):exec(open(sys.argv[3]+"/check.py").read())
sys.argv[1]=sys.argv[4]
import last,cand3
# NV-G30 ajustado solo con el otro grupo, en los mismos momentos
_,_,Qn,_=last.mk(last.UOM)
def put(ids,Q):
    for p in ids:
        F=cand3.P[p];i=np.searchsorted(np.round(F[:,0]*6e4),D[p][:,0]);assert np.abs(F[i,0]*6e4-D[p][:,0]).max()<1,p
        for h in (15,30):D[p][:,k0(h)+4]=F[i,1]+Q(p,h)[i]
put(NEW,Qn)
print("comprobación 30:",av(NEW,30,"g30")[0][0])
def mard(ids,h,m):
    r=[]
    for i in ids:
        y,p,_,_=g(D[i],h,m);o=np.isfinite(y)&np.isfinite(p);r.append((np.abs(p-y)/y)[o].mean()*100)
    return np.mean(r)
for h in (15,30,60,90,120):
    for m in ["rep","el30","g30","g120"]:
        if h>30 and m in("g30","el30"):continue
        a,R=av(NEW,h,m);print(h,m,"rmse %.1f medio %.1f 20/20 %.0f margen %.0f ±%.0f"%(a[0],a[1],a[3],a[4],a[5]),"MARD %.1f"%mard(NEW,h,m),"mejor persona %.1f peor %.1f"%(R[:,0].min(),R[:,0].max()),"n",sum(np.isfinite(g(D[i],h,m)[0]).sum() for i in NEW))
F["baja y <80"]=lambda d:(d[:,1]<80)&(rate(d)<=-1)
for n,f in F.items():print(f"{n:10}"," ".join("%s%d %.1f"%(m,h,av(NEW,h,m,f)[0][0]) for h,m in ((30,"rep"),(30,"g30"),(30,"g120"),(60,"rep"),(60,"g120"))))
for n,a,b in (("<3",0,3),("3-7",3,7),("7-14",7,14),("14-30",14,30),(">30",30,999)):
    f=lambda d:(d[:,2]>=a)&(d[:,2]<b);x=[av(NEW,h,m,f)[0][0] for h,m in ((60,"rep"),(60,"g120"),(30,"g30"),(30,"g120"))];print("historial",n,"60: rep %.1f g120 %.1f mejora %.0f%% | 30: g30 %.1f g120 %.1f"%(x[0],x[1],100*(1-x[1]/x[0]),x[2],x[3]))
X=np.concatenate([D[i] for i in NEW]);ends=[];
for m in ("g30","g120","el30"):
    y,p,_,_=g(X,30,m);o=np.isfinite(y)&np.isfinite(p)&(X[:,1]>=70);t=y[o]<70;q=p[o]<70;print(m,"ve %.0f%% acierta %.0f%% sesgo %+.0f"%(100*q[t].mean(),100*t[q].mean(),(p-y)[o][t].mean()),"n bajas",t.sum())
