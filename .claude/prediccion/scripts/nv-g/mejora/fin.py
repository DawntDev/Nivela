import sys;sys.path.insert(0,sys.argv[3])
import numpy as np;from cand3 import *
def X(p,k):
    g=v(p,"g");m=v(p,"mean")-g;a=v(p,"s9");b=v(p,"s20");o=np.ones(len(g))
    return np.column_stack({"s":[a,b,m],"sb":[a,b,m,pos(80-g)],"sbc":[a,b,m,pos(80-g),pos(-a),pos(-a)*pos(130-g)/50,o],"sbc1":[a,m,pos(80-g),pos(-a),pos(-a)*pos(130-g)/50,o],"sbs":[a,b,m,pos(80-g),pos(-a)*pos(130-g)/50]}[k])
def fit(ids,k,h):
    A=b=0
    for p in ids:
        y=tg(p,h);o=np.isfinite(y);x=X(p,k)[o];A=A+x.T@x/o.sum();b=b+x.T@y[o]/o.sum()
    return np.linalg.solve(A+1e-3*np.diag(np.diag(A)),b)
def mfit(ids,f,h):
    A=b=0
    M=lambda p:np.column_stack([np.ones(len(v(p,"g"))),np.abs(v(p,"s9")),v(p,"sd")/10,v(p,"g")/100])
    for p in ids:
        y=tg(p,h);o=np.isfinite(y);x=M(p)[o];e=np.abs(f(p)-y)[o];A=A+x.T@x/o.sum();b=b+x.T@e/o.sum()
    w=np.linalg.solve(A,b);r=np.concatenate([np.random.default_rng(0).choice((np.abs(f(p)-tg(p,h))/np.maximum(M(p)@w,2))[np.isfinite(tg(p,h))],4000) for p in ids])
    q=np.quantile(r,.68);return lambda p:q*np.maximum(M(p)@w,2),w*q
rng=np.random.default_rng(1)
for h in (15,30):
    print(f"\n## {h} min: RMSE  nuevas(<-UOM) | UOM(<-nuevas) | tu sensor con cada ajuste || mejor en / peor")
    b=[res(lambda p:cur(p,h),t,h)[0][:,0] for t in (NEW,UOM,["TU"])];print("hoy",["%.2f"%x.mean() for x in b])
    for k in ("s","sb","sbs","sbc1","sbc"):
        wu,wn=fit(UOM,k,h),fit(NEW,k,h);F=lambda w:(lambda p:X(p,k)@w)
        r=[res(F(w),t,h)[0] for w,t in ((wu,NEW),(wn,UOM),(wu,["TU"]),(wn,["TU"]))];d=np.r_[b[0]-r[0][:,0],b[1]-r[1][:,0]];bs=d[rng.integers(0,len(d),(4000,len(d)))].mean(1)
        print(f"{k:5}",["%.2f"%x[:,0].mean() for x in r],f"|| {(d>0).sum()}/{len(d)} peor {d.min():+.2f} media {d.mean():+.2f} IC95 {np.percentile(bs,2.5):+.2f}..{np.percentile(bs,97.5):+.2f} | <70:",["%.1f"%np.nanmean(x[:,1]) for x in r],"baj",["%.1f"%np.nanmean(x[:,3]) for x in r]);
        if k in("sbs","sbc","s"):print("      ",np.round(wu,3).tolist(),np.round(wn,3).tolist())
h=30;k="sbs";print("\n## margen 30 min: fijo ±(16+ruido) de hoy ≈62-65%. Variable:")
for te,tr,n in ((NEW,UOM,"nuevas"),(UOM,NEW,"UOM"),(["TU"],UOM,"tu"),(["TU"],NEW,"tu")):
    w=fit(tr,k,h);f=lambda p:X(p,k)@w;m,c=mfit(tr,f,h);R=[]
    for p in te:
        y=tg(p,h);o=np.isfinite(y);e=np.abs(f(p)-y)[o];q=m(p)[o];s=np.abs(v(p,"s9"))[o];hoy=np.abs(cur(p,h)-y)[o]<=16
        R.append([(e<=q).mean(),(e<=q)[s<.5].mean(),(e<=q)[s>=1.5].mean(),hoy.mean(),hoy[s<.5].mean(),hoy[s>=1.5].mean(),q.mean(),np.quantile(q,.1),np.quantile(q,.9)])
    R=np.array(R);print(n,"var total/estable/rápido %.0f/%.0f/%.0f | fijo16 %.0f/%.0f/%.0f"%tuple(100*R[:,:6].mean(0)),"| ancho medio ±%.0f (p10 %.0f p90 %.0f)"%tuple(R[:,6:].mean(0)),"personas 60-76%:",((R[:,0]>.6)&(R[:,0]<.76)).sum(),"de",len(te))
