import sys;sys.path.insert(0,sys.argv[2])
import numpy as np;from cand3 import P,v,tg,pos,NEW,UOM
H=[5,10,15,20,30];ALL=NEW+UOM
def old(p,h):
    f=min(1,max(0,(h-15)/15));k=.697+(.623-.697)*f;q=.048*h/15 if h<15 else .048+(.115-.048)*f
    return k*(v(p,"l9")*(1-np.exp(-h/5))+v(p,"s9")*40*(1-np.exp(-h/40)))+q*(v(p,"mean")-v(p,"g"))
def X(p):
    g=v(p,"g");a=v(p,"s9");return np.column_stack([a,v(p,"s20"),v(p,"mean")-g,pos(80-g),pos(-a)*pos(130-g)])
def fit(ids,h):
    A=b=0
    for p in ids:
        y=tg(p,h);o=np.isfinite(y);x=X(p)[o];A=A+x.T@x/o.sum();b=b+x.T@y[o]/o.sum()
    return np.linalg.solve(A+1e-3*np.diag(np.diag(A)),b)
def q(h,w15,w30):return h*(30-h)/225*w15+h*(h-15)/450*w30
def half(w,h):
    k,pl={15:(.697,.048),30:(.623,.115)}[h];return (w+np.array([k*40*(1-np.exp(-h/40)),0,pl,0,0]))/2
def mk(ids):
    w={h:fit(ids,h) for h in(15,30)};c={h:half(w[h],h) for h in w}
    def Q(p,h,guard=True):
        r=X(p)@q(h,c[15],c[30])
        if not guard:return r
        low=np.minimum.reduce([np.zeros(len(r))]+[X(p)@q(k,c[15],c[30]) for k in range(5,h+1,5)])
        return np.where(v(p,"s9")<=-.5,low,r)
    def Pn(p,h):
        n=X(p)@q(h,w[15],w[30]);return (n+old(p,h))/2
    return w,c,Q,Pn
def rm(f,ids,h,mask=None):
    r=[]
    for p in ids:
        y=tg(p,h);o=np.isfinite(y)
        if mask is not None:o&=mask(p)
        if o.sum()>=30:r.append(np.sqrt(((f(p,h)-y)[o]**2).mean()))
    return np.array(r)
if __name__=="__main__":
    low=lambda p:(v(p,"g")<70);lf=lambda p:(v(p,"g")<80)&(v(p,"s9")<=-1)
    for te,tr,n in((NEW,UOM,"nuevas"),(UOM,NEW,"UOM")):
        w,c,Q,Pn=mk(tr)
        for h in H:
            o,a,b,d=rm(old,te,h),rm(Pn,te,h),rm(lambda p,h:Q(p,h,False),te,h),rm(Q,te,h)
            print(n,h,"hoy %.2f | mitad %.2f | sin nivel %.2f | +tope %.2f"%(o.mean(),a.mean(),b.mean(),d.mean()),"mejor",(d<o).sum(),"/",len(te),"peor %+.2f"%(d-o).max(),
              "| <70: %.1f %.1f %.1f"%(rm(old,te,h,low).mean(),rm(lambda p,h:Q(p,h,False),te,h,low).mean(),rm(Q,te,h,low).mean()),"| <80 cayendo: %.1f %.1f %.1f"%(rm(old,te,h,lf).mean(),rm(lambda p,h:Q(p,h,False),te,h,lf).mean(),rm(Q,te,h,lf).mean()))
        for g in (45,60,75):
            s=[];
            for p in te:
                m=(np.abs(v(p,"g")-g)<8)&(v(p,"s9")<=-1)&np.isfinite(tg(p,30));s+=list(np.c_[tg(p,30)[m],Q(p,30,False)[m],old(p,30)[m]])
            s=np.array(s);print("   cayendo y en",g,"n",len(s),"sube de verdad %.0f%%"%(100*(s[:,0]>0).mean()),"cambio real medio %+.0f | sin tope dice %+.0f y pinta subida %.0f%% | hoy %+.0f"%(s[:,0].mean(),s[:,1].mean(),100*(s[:,1]>0).mean(),s[:,2].mean()))
    w,c,Q,Pn=mk(ALL);print("FINAL 15",np.round(c[15],4).tolist(),"\nFINAL 30",np.round(c[30],4).tolist())
    # margen: |fallo| segun ritmo, variación del día y nivel
    M=lambda p:np.column_stack([np.ones(len(v(p,"g"))),np.abs(v(p,"s9")),v(p,"sd"),v(p,"g")])
    def mf(ids,f,h):
        A=b=0
        for p in ids:
            y=tg(p,h);o=np.isfinite(y);x=M(p)[o];A=A+x.T@x/o.sum();b=b+x.T@np.abs(f(p,h)-y)[o]/o.sum()
        k=np.linalg.solve(A,b);lo=3 if h==15 else 6
        r=np.concatenate([np.random.default_rng(0).choice((np.abs(f(p,h)-tg(p,h))/np.maximum(M(p)@k,lo))[np.isfinite(tg(p,h))],4000) for p in ids]);return k*np.quantile(r,.68),lo*np.quantile(r,.68)
    for te,tr,n in((NEW,UOM,"nuevas"),(UOM,NEW,"UOM"),(ALL,ALL,"FINAL")):
        _,_,Q2,_=mk(tr);m={h:mf(tr,Q2,h) for h in(15,30)}
        for h in H:
            R=[];
            for p in te:
                y=tg(p,h);o=np.isfinite(y)
                if o.sum()<100:continue
                e=np.abs(Q2(p,h)-y);z=np.maximum(q(h,M(p)@m[15][0],M(p)@m[30][0]),q(h,m[15][1],m[30][1]))
                s=np.abs(v(p,"s9"));R.append([(e<=z)[o].mean(),(e<=z)[o&(s<.5)].mean(),(e<=z)[o&(s>=1.5)].mean(),z[o].mean(),*np.quantile(z[o],[.1,.9])])
            print("margen",n,h,"total %.0f estable %.0f rápido %.0f | ±%.0f (%.0f a %.0f)"%tuple(np.array(R).mean(0)*[100,100,100,1,1,1]))
        if n=="FINAL":print({h:(np.round(m[h][0],4).tolist(),round(m[h][1],2)) for h in m})
