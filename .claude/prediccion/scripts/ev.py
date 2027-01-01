import os; os.environ['OMP_NUM_THREADS']='2'
import pandas as pd,numpy as np,lightgbm as lgb,sys,warnings; warnings.filterwarnings('ignore')
from concurrent.futures import ProcessPoolExecutor
from sklearn.linear_model import Ridge; from sklearn.preprocessing import StandardScaler; from sklearn.pipeline import make_pipeline
from sklearn.metrics import roc_auc_score
HS=[30,60,90,120,180,240]; LAGS=[5,10,15,20,25,30,45,60,75,90,120,150,180]
CGM=['g','slope','m24','sd24','hs','hc']+[f'l{l}' for l in LAGS]
D=pd.read_pickle('all.pkl'); sids=np.array(sorted(D.sid.unique())); np.random.default_rng(3).shuffle(sids)
D['fold']=D.sid.map({s:i%5 for i,s in enumerate(sids)}); D['w']=1/D.groupby('sid').g.transform('size')*1000
IC=lambda h:['i0','c0',f'iuse{h}',f'cuse{h}','i1h','i2h','c1h','c2h','isince','csince']
FUT=lambda h:[f'ifut{h}',f'cfut{h}']
P=dict(n_estimators=250,learning_rate=.05,num_leaves=31,min_child_samples=200,subsample=.7,subsample_freq=1,colsample_bytree=.7,reg_lambda=5,verbose=-1,n_jobs=2,random_state=0)
def lg(tr,te,F,y): 
    return lgb.LGBMRegressor(**P).fit(tr[F],tr[y]-tr.g,sample_weight=tr.w).predict(te[F])+te.g.values
def lin(tr,te,F,y):
    f=lambda d:d[F].ffill(axis=1).fillna(0)
    m=make_pipeline(StandardScaler(),Ridge(10)); m.fit(f(tr),tr[y]-tr.g,ridge__sample_weight=tr.w); return m.predict(f(te))+te.g.values
def reg(a):
    h,k=a; y=f'y{h}'; X=D[D[y].notna()].copy(); X['dn']=X[f'niv{h}']-X.g; X['dm']=X.m24-X.g
    tr,te=X[X.fold!=k],X[X.fold==k]; o=te[['sid','t','g',y,'logged',f'niv{h}',f'nlo{h}',f'nhi{h}']].copy(); o.columns=['sid','t','g','y','logged','niv','nlo','nhi']; o['h']=h
    o['niv3']=lin(tr,te,['dn','dm'],y); o['ridge']=lin(tr,te,CGM,y); o['lgb']=lg(tr,te,CGM,y)
    trl,tel=tr[tr.logged],te[te.logged]
    for n,F in(('L_cgm',CGM),('L_ic',CGM+IC(h)),('L_oracle',CGM+IC(h)+FUT(h))): o.loc[tel.index,n]=lg(trl,tel,F,y)
    q=X.groupby('sid').t.transform(lambda s:s.quantile(.7)); past=X.t<q-h; own=(X.fold==k)
    te2=X[own&~(X.t<q)]; t2=X[(~own)|past]; o.loc[te2.index,'pers']=lg(t2,te2,CGM,y); return o
def low(a):
    H,k,night=a; y=f'low{H}'; X=D[D[y].notna()&(D.g>=70)]
    if night: X=X[(X.hod>=22)|(X.hod<1)]
    h=min(H,240); F=CGM+IC(h); tr,te=X[X.fold!=k],X[X.fold==k]
    p=lgb.LGBMClassifier(**{**P,'learning_rate':.03,'min_child_samples':100}).fit(tr[F],tr[y],sample_weight=tr.w).predict_proba(te[F])[:,1]
    o=te[['sid','g','p25',y]].copy(); o.columns=['sid','g','p25','y']; o['p']=p; o['H']=('noche ' if night else '')+str(H); return o
if __name__=='__main__':
    if sys.argv[1]=='reg':
        with ProcessPoolExecutor(10) as p: O=pd.concat(p.map(reg,[(h,k) for h in HS[::-1] for k in range(5)]))
        O.to_pickle('reg.pkl'); rm=lambda d,c:d.assign(e=(d[c]-d.y)**2).groupby('sid').e.mean().pow(.5)
        def tab(d,cs,ttl):
            r={}
            for h,x in d.groupby('h'):
                n=x.groupby('sid').y.transform('size')>=150; x=x[n].assign(last=x.g,clim=x.groupby('sid').y.transform('mean')); r[h]={c:rm(x,c).mean() for c in ['last','clim']+cs}; r[h]['personas']=x.sid.nunique()
            print('\n'+ttl); print(pd.DataFrame(r).round(1).to_string())
        tab(O,['niv','niv3','ridge','lgb'],'RMSE medio por persona, personas no vistas, todo'); tab(O[O.logged],['niv','L_cgm','L_ic','L_oracle'],'RMSE con insulina y comida registradas')
        tab(O[O.pers.notna()],['niv','lgb','pers'],'RMSE ultimo 30% del tiempo: sin/ con historial propio')
        print('\nfiabilidad'); 
        for h,x in O.groupby('h'):
            sd=x.groupby('sid').y.transform('mean'); e=(x.lgb-x.y).abs(); en=(x.niv-x.y).abs(); by=lambda s:s.groupby(x.sid).mean().mean()
            print(h,'R2 niv %.2f lgb %.2f'%tuple(1-by((x[c]-x.y)**2)/by((sd-x.y)**2) for c in('niv','lgb')),'cobertura margen Nivela %.0f%%'%(100*by((x.y>=x.nlo)&(x.y<=x.nhi))),'| semiancho 68%%: niv %.0f lgb %.0f; 80%% lgb %.0f'%(en.quantile(.68),e.quantile(.68),e.quantile(.8)),'| sesgo niv en <70: ',round((x.niv-x.y)[x.y<70].mean(),1),'lgb',round((x.lgb-x.y)[x.y<70].mean(),1))
        b=O[(O.h==60)&O.logged]; A,B=rm(b,'L_cgm'),rm(b,'L_ic'); print('60 min: +insulina/comida mejora en',(B<A).sum(),'de',len(A),'personas')
    else:
        T=[(H,k,0) for H in(30,60,120,240) for k in range(5)]+[(420,k,1) for k in range(5)]
        with ProcessPoolExecutor(5) as p: O=pd.concat(p.map(low,T))
        for H,x in O.groupby('H',sort=False):
            y=x.y==1; s=f'{H:>9}: n={len(x)} prevalencia {y.mean():.3f} AUC {roc_auc_score(y,x.p):.3f} (solo glucosa actual {roc_auc_score(y,-x.g):.3f})'
            for sp in(.9,.95):
                a=x.p>x.p[~y].quantile(sp); s+=f' | esp {sp}: sens {a[y].mean():.2f} VPP {y[a].mean():.2f}'
            print(s)
            if H in('30','60'):
                a=(x.p25<70)&(x.g-x.p25>=5); sp=1-a[~y].mean(); b=x.p>x.p[~y].quantile(sp); print(f'           alarma Nivela actual: sens {a[y].mean():.2f} esp {sp:.3f} VPP {y[a].mean():.2f}; modelo a igual esp: sens {b[y].mean():.2f} VPP {y[b].mean():.2f}')
