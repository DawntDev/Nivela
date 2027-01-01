import sys,time,ev; from ev import *
D=ev.D=pd.read_pickle('pat.pkl').join(ev.D[['fold','w']])
PAT=lambda h:[f'pl{h}',f'pd{h}',f'ps{h}',f'kn{h}']
rm=lambda d,c:d.assign(e=(d[c]-d.y)**2).groupby('sid').e.mean().pow(.5)
def reg2(a):
    h,k=a; y=f'y{h}'; X=D[D[y].notna()].copy(); ic=IC(h); X.loc[~X.logged,ic]=np.nan
    tr,te=X[X.fold!=k],X[X.fold==k]; o=te[['sid','t','g',y,'logged','days',f'niv{h}']].copy(); o.columns=['sid','t','g','y','logged','days','niv']; o['h']=h
    o['cgm']=lg(tr,te,CGM,y); o['pat']=lg(tr,te,CGM+PAT(h),y); o['capas']=lg(tr,te,CGM+PAT(h)+ic,y); return o
# --- genético: MEMORY, DAMPING, y pesos de tendencia, media 24 h, patrón diario, parecidos
LO=np.array([3,10,0,0,-.3,-.3]); HI=np.array([30,120,1.3,1,1,1.3])
def win(x):
    A=np.r_[0,5,10,15,20,25,30]; V=np.c_[np.zeros(len(x)),x[[f'l{l}' for l in A[1:]]].to_numpy()]; return -A.astype(float),V
def pred(th,A,V,E,h):
    w=np.where(np.isnan(V),0,np.exp(A/th[0])); v=np.nan_to_num(V); W=w.sum(1); mx=(w*A).sum(1)/W; my=(w*v).sum(1)/W; q=(w*(A-mx[:,None])**2).sum(1)
    s=np.clip((w*(A-mx[:,None])*(v-my[:,None])).sum(1)/np.maximum(q,1e-6),-4,4)
    return th[2]*(my-s*mx+s*th[1]*(1-np.exp(-h/th[1])))+E@th[3:]
def ga(A,V,E,y,h,seed=0,pop=40,gen=40):
    r=np.random.default_rng(seed); P=LO+r.random((pop,6))*(HI-LO); f=lambda p:np.mean((pred(p,A,V,E,h)-y)**2); S=np.array([f(p) for p in P])
    for _ in range(gen):
        i=r.integers(0,pop,(2,pop,3)); pa,pb=(P[j[np.arange(pop),S[j].argmin(1)]] for j in i)
        u=r.random((pop,6)); C=u*pa+(1-u)*pb+(r.random((pop,6))<.3)*r.normal(0,.08,(pop,6))*(HI-LO); C=np.clip(C,LO,HI); C[0]=P[S.argmin()]; P=C; S=np.array([f(p) for p in P])
    return P[S.argmin()]
def per(a):
    h,s=a; y=f'y{h}'; X=D[D[y].notna()]; x=X[X.sid==s]; q=x.t.quantile(.7); tr,te=x[x.t<q-h],x[x.t>=q]
    if len(te)<150: return None
    ot=X[X.sid!=s].sample(6000,random_state=0,weights='w'); ex=lambda d:np.c_[d.m24-d.g,d[f'pd{h}'].fillna(0),d[f'kn{h}'].fillna(0)]; Y=lambda d:(d[y]-d.g).to_numpy()
    e=lambda p:np.sqrt(np.mean((p-Y(te))**2)); r=dict(h=h,sid=s,ultimo=e(0),nivela=np.sqrt(np.mean((te[f'niv{h}']-te[y])**2)))
    t0=time.time(); G=ga(*win(ot),ex(ot),Y(ot),h); r['gen_todos']=e(pred(G,*win(te),ex(te),h)); r['s_ga']=time.time()-t0
    G=ga(*win(tr),ex(tr),Y(tr),h); r['gen_propio']=e(pred(G,*win(te),ex(te),h))
    F=lambda d:np.c_[d[['l5','l10','l15','l20','l30','l45','l60','l90','l120']].ffill(axis=1).fillna(0),ex(d),np.ones(len(d))]
    t0=time.time(); A,b=F(ot),Y(ot); M=A.T@A/len(A)+.5*np.eye(A.shape[1]); c=np.linalg.solve(M,A.T@b/len(A)); r['min_todos']=e(F(te)@c); r['s_min']=time.time()-t0
    A2,b2=F(tr),Y(tr); n=len(A2); m=2000; c2=np.linalg.solve(A2.T@A2+m*M,A2.T@b2+m*M@c); r['min_propio']=e(F(te)@c2); return r
def low2(a):
    H,k,night=a; y=f'low{H}'; X=D[D[y].notna()&(D.g>=70)].copy(); 
    if night: X=X[(X.hod>=22)|(X.hod<1)]
    h=min(H,240); ic=IC(h); X.loc[~X.logged,ic]=np.nan; tr,te=X[X.fold!=k],X[X.fold==k]; o=te[['sid',y]].copy(); o.columns=['sid','y']; o['H']=H
    for n,F in(('cgm',CGM),('pat',CGM+PAT(h)+[f'pf{H}']),('capas',CGM+PAT(h)+[f'pf{H}']+ic)):
        o[n]=lgb.LGBMClassifier(**{**P,'learning_rate':.03,'min_child_samples':100}).fit(tr[F],tr[y],sample_weight=tr.w).predict_proba(te[F])[:,1]
    return o
if __name__=='__main__':
    m=sys.argv[1]
    if m=='reg':
        with ProcessPoolExecutor(6) as p: O=pd.concat(p.map(reg2,[(h,k) for h in(240,120,60) for k in range(5)]))
        cs=['niv','cgm','pat','capas']
        for n,x in(('todo',O),('SIN registros',O[~O.logged]),('CON registros',O[O.logged])):
            x=x[x.groupby(['h','sid']).y.transform('size')>=150]; print(n,x.sid.nunique(),'personas'); print(pd.DataFrame({h:{c:rm(z,c).mean() for c in cs}|{'patrones mejora a':(rm(z,'pat')<rm(z,'cgm')).sum(),'capas mejora a pat':(rm(z,'capas')<rm(z,'pat')).sum()} for h,z in x.groupby('h')}).round(1).to_string())
        x=O[O.h==120]; b=pd.cut(x.days,[0,3,7,14,30,999]); print('120 min segun dias de historial: RMSE cgm / patrones'); print(x.assign(a=(x.cgm-x.y)**2,p=(x.pat-x.y)**2).groupby(b)[['a','p']].mean().pow(.5).round(1).T.to_string())
    elif m=='ga':
        with ProcessPoolExecutor(12) as p: R=pd.DataFrame([r for r in p.map(per,[(h,s) for h in(60,120) for s in D.sid.unique()]) if r])
        print(R.drop(columns='sid').groupby('h').mean().round(3).T.to_string()); print(R.groupby('h').apply(lambda z:pd.Series({'gen_propio<nivela':(z.gen_propio<z.nivela).sum(),'gen_propio<gen_todos':(z.gen_propio<z.gen_todos).sum(),'min_propio<min_todos':(z.min_propio<z.min_todos).sum(),'min_propio<gen_propio':(z.min_propio<z.gen_propio).sum(),'n':len(z)})).to_string())
    else:
        with ProcessPoolExecutor(5) as p: O=pd.concat(p.map(low2,[(H,k,H==420) for H in(60,120,420) for k in range(5)]))
        for H,x in O.groupby('H'): print('baja en',H,'min' if H<420 else '(noche)','AUC',{c:round(roc_auc_score(x.y,x[c]),3) for c in('cgm','pat','capas')})
