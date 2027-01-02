import numpy as np,sys,warnings
warnings.filterwarnings("ignore")
from concurrent.futures import ProcessPoolExecutor
Z=np.load(sys.argv[1]);C=list(Z["cols"]);P={k:Z[k] for k in Z.files if k!="cols"}
NEW=[p for p in P if p[0]=="B" or p=="T1G"];UOM=[p for p in P if p[0]=="U"]
I={c:i for i,c in enumerate(C)};v=lambda p,c:P[p][:,I[c]]
def cur(p,h):
    k,q={15:(.697,.048),30:(.623,.115)}[h];return k*(v(p,"l9")*(1-np.exp(-h/5))+v(p,"s9")*40*(1-np.exp(-h/40)))+q*(v(p,"mean")-v(p,"g"))
pos=lambda x:np.maximum(0,x)
def fe(p,kind,rng=None):
    g=v(p,"g");m=v(p,"mean")-g;one=np.ones(len(g))
    S=[v(p,"s4"),v(p,"s9"),v(p,"s20")];L=[v(p,"l4"),v(p,"l9")]
    if kind=="2v":return np.column_stack([S[0],S[1],S[2],L[0],m])
    if kind=="2vc":return np.column_stack([S[0],S[1],S[2],L[0],m,pos(80-g),pos(-S[1]),pos(-S[1])*pos(130-g)/50,one])
    if kind=="1vc":return np.column_stack([S[1],L[1],m,pos(80-g),pos(-S[1]),pos(-S[1])*pos(130-g)/50,one])
    if kind=="ns":return np.column_stack([x/1.5 for x in S]+[x/8 for x in L]+[m/50,(g-150)/60])
    if kind=="n1":return np.column_stack([S[1]/1.5,S[2]/1.5,m/50,(g-150)/60])
    if kind=="n0":return np.column_stack([S[1]/1.5,m/50,(g-150)/60])
tg=lambda p,h:v(p,f"y{h}")-v(p,"g")
def stack(ids,k,h,n=None,seed=0):
    r=np.random.default_rng(seed);x=[];y=[];w=[]
    for p in ids:
        t=tg(p,h);o=np.flatnonzero(np.isfinite(t))
        if n:o=r.choice(o,n,replace=len(o)<n)
        x.append(fe(p,k)[o]);y.append(t[o]);w.append(np.full(len(o),1/len(o)))
    return np.concatenate(x),np.concatenate(y),np.concatenate(w)
def train(a):
    name,tr,h=a
    from threadpoolctl import threadpool_limits
    with threadpool_limits(2):
        if name[0] in"12":
            x,y,w=stack(tr,name,h);A=(x*w[:,None]).T@x;b=(x*w[:,None]).T@y;return np.linalg.solve(A+1e-2*np.diag(np.diag(A)),b)
        from sklearn.neural_network import MLPRegressor as N
        k,u=name.split("-");x,y,_=stack(tr,k,h,6000)
        return [N(hidden_layer_sizes=(int(u),),activation="tanh",alpha=1e-3,batch_size=1024,learning_rate_init=3e-3,max_iter=25,random_state=q).fit(x,y/20) for q in range(2)]
def pred(name,M,p,h):
    if name=="hoy":return cur(p,h)
    if name=="repetir":return 0*v(p,"g")
    if name[0] in"12":return fe(p,name)@M
    return np.mean([m.predict(fe(p,name.split("-")[0])) for m in M],0)*20
def res(f,ids,h):
    r=[];L=[]
    for p in ids:
        y=tg(p,h);o=np.isfinite(y);q=f(p);e=(q-y)[o];g=v(p,"g")[o];s=v(p,"s9")[o]
        z=lambda m:np.sqrt((e[m]**2).mean()) if m.sum()>30 else np.nan
        r.append([z(g>0),z(g<70),z(s>=1),z(s<=-1)]);m=g>=70;L.append(np.c_[(y[o]+g)[m]<70,(q[o]+g)[m]])
    L=np.concatenate(L);t=L[:,0]>0;return np.array(r),((L[t,1]<70).mean()*100,(t[L[:,1]<70]).mean()*100)
NM=["2v","2vc","1vc","n0-8","n1-8","ns-8","ns-16"]
if __name__=="__main__":
    J=[(n,tr,h) for n in NM for tr in (UOM,NEW) for h in (15,30)]
    with ProcessPoolExecutor(9) as ex:R=dict(zip([(a[0],a[1] is UOM,a[2]) for a in J],ex.map(train,J)))
    for te,u,t in ((NEW,True,"21 nuevas (ajustado en UOM)"),(UOM,False,"16 UOM (ajustado en nuevas)"),(["TU"],True,"tu sensor, ajustado en UOM"),(["TU"],False,"tu sensor, ajustado en nuevas")):
        for h in (15,30):
            print(f"\n## {t} {h} min   RMSE | ahora<70 subiendo bajando | mejor en | cruza70 ve/acierta")
            b=None
            for n in ["repetir","hoy"]+NM:
                r,l=res(lambda p:pred(n,R.get((n,u,h)),p,h),te,h)
                if n=="hoy":b=r[:,0]
                print(f"{n:8}%6.2f | %5.1f %5.1f %5.1f |"%tuple(np.nanmean(r,0)),"" if b is None else f"{(r[:,0]<b-1e-9).sum()}/{len(te)} peor {(r[:,0]-b).max():+.2f}",f"| {l[0]:.0f}% / {l[1]:.0f}%")
    import pickle;pickle.dump(R,open(sys.argv[2],"wb"))
    for n in ("2v","2vc","1vc"):print(n,[np.round(R[(n,u,30)],2).tolist() for u in (True,False)])
    print("\nmezcla mitad hoy + mitad candidata, 30 min (nuevas | UOM | tu sensor con cada ajuste)")
    for n in NM:
        mix=lambda u:(lambda p:(cur(p,30)+pred(n,R[(n,u,30)],p,30))/2)
        print(n,*["%.2f"%np.mean(res(mix(u),te,30)[0][:,0]) for te,u in ((NEW,True),(UOM,False),(["TU"],True),(["TU"],False))])
