"""Patrones propios, solo con pasado: misma hora en los 14 días previos y momentos parecidos (kNN)."""
import os; os.environ['OMP_NUM_THREADS']='1'
import numpy as np,pandas as pd,warnings; warnings.filterwarnings('ignore')
from concurrent.futures import ProcessPoolExecutor
from prep import load,interp
D=pd.read_pickle('all.pkl'); HP=[60,120,240]
def one(a):
    sid,t,g=a; x=D[D.sid==sid]; T=x.t.to_numpy(); o=pd.DataFrame(index=x.index); o['days']=(T-t[0])/1440
    for h in HP:
        L,E=[],[]
        for d in range(1,15):
            for s in(-15,0,15):
                b=interp(t,g,T+h+s-1440*d); L.append(b); E.append(b-interp(t,g,T+s-1440*d))
        o[f'pl{h}']=np.nanmean(L,0)-x.g; o[f'pd{h}']=np.nanmean(E,0); o[f'ps{h}']=np.nanstd(E,0)
    F=np.c_[x[['l15','l30','l60','l90','l120']].fillna(0)/15,x.g/25,x.hs*1.5,x.hc*1.5].astype('f4'); Y=x[[f'y{h}' for h in HP]].to_numpy()-x.g.to_numpy()[:,None]
    R=np.full((len(T),3),np.nan); q=(F**2).sum(1)
    for c in range(0,len(T),500):
        e=min(c+500,len(T)); d2=q[c:e,None]+q[None]-2*F[c:e]@F.T; d2[T[None,:]+261>T[c:e,None]]=np.inf
        k=min(40,len(T)-1); ix=np.argpartition(d2,k,1)[:,:k]; ok=np.isfinite(np.take_along_axis(d2,ix,1)); v=Y[ix]; v[~ok]=np.nan
        m=np.nanmean(v,1); m[ok.sum(1)<20]=np.nan; R[c:e]=m
    for j,h in enumerate(HP): o[f'kn{h}']=R[:,j]
    for H in(60,120,420):
        c=np.zeros(len(T)); n=np.zeros(len(T))
        for d in range(1,15):
            a,b=np.searchsorted(t,T-1440*d),np.searchsorted(t,T-1440*d+H); ok=(b-a)>=H/15*.8
            z=np.r_[0,np.cumsum(g<70)]; c+=ok&(z[b]>z[a]); n+=ok
        o[f'pf{H}']=np.where(n>=3,c/np.maximum(n,1),np.nan)
    return o
if __name__=='__main__':
    S=[(s[0],s[1],s[2]) for s in load('../data') if s[0] in set(D.sid)]
    with ProcessPoolExecutor(12) as p: O=pd.concat(p.map(one,S))
    pd.concat([D,O.loc[D.index]],axis=1).to_pickle('pat.pkl'); print(O.describe().loc[['count','mean']].round(2).to_string())
