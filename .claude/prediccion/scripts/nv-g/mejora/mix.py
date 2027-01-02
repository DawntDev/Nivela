import sys;src=open(sys.argv[3]+"/fin.py").read().split("rng=np.random")[0];exec(src)
rng=np.random.default_rng(1)
for h in (15,30):
    wu,wn=fit(UOM,"sbs",h),fit(NEW,"sbs",h);G=lambda w:(lambda p:(X(p,"sbs")@w+cur(p,h))/2)
    T=((wu,NEW),(wn,UOM),(wu,["TU"]),(wn,["TU"]));r=[res(G(w),t,h) for w,t in T];b=[res(lambda p:cur(p,h),t,h) for w,t in T]
    print(h,"hoy",["%.2f"%x[0][:,0].mean() for x in b],"mitad",["%.2f"%x[0][:,0].mean() for x in r])
    for j,n in ((1,"<70"),(2,"sube"),(3,"baja")):print("   ",n,["%.1f>%.1f"%(np.nanmean(a[0][:,j]),np.nanmean(c[0][:,j])) for a,c in zip(b,r)])
    d=np.r_[b[0][0][:,0]-r[0][0][:,0],b[1][0][:,0]-r[1][0][:,0]];bs=d[rng.integers(0,len(d),(4000,len(d)))].mean(1);print("    mejor",(d>0).sum(),"de",len(d),"peor %.2f media %.2f IC95 %.2f..%.2f"%(d.min(),d.mean(),*np.percentile(bs,[2.5,97.5])),"cruza70 ve/acierta",[x[1] for x in r[:2]])
    if h==30:
        for w,t,tr,n in ((wu,NEW,UOM,"nuevas"),(wn,UOM,NEW,"UOM"),(wu,["TU"],UOM,"tu"),(wn,["TU"],NEW,"tu")):
            f=G(w);m,c=mfit(tr,f,h);print("    margen variable",n,"%.0f%%"%np.mean([100*(np.abs(f(p)-tg(p,h))<=m(p))[np.isfinite(tg(p,h))].mean() for p in t]),"±%.0f"%np.mean([m(p).mean() for p in t]))
    y=[];
    i=(v("TU","t")//360).astype(int);o=np.isfinite(tg("TU",h));u=np.unique(i[o])
    for w in (wu,wn):
        e1=(cur("TU",h)-tg("TU",h))**2;e2=(G(w)("TU")-tg("TU",h))**2;a=np.array([[e1[o&(i==k)].sum(),e2[o&(i==k)].sum(),(o&(i==k)).sum()] for k in u])
        q=a[rng.integers(0,len(u),(4000,len(u)))].sum(1);z=np.sqrt(q[:,0]/q[:,2])-np.sqrt(q[:,1]/q[:,2]);print("    tu sensor, mejora IC95 %.2f..%.2f"%tuple(np.percentile(z,[2.5,97.5])))
