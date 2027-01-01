import pandas as pd,numpy as np
D=pd.read_pickle('all.pkl'); O=pd.read_pickle('reg.pkl'); w=1/D.groupby('sid').g.transform('size')
for h in(30,60,90,120):
    k=D[f'y{h}'].notna(); A=np.c_[D[f'niv{h}']-D.g,D.m24-D.g,np.ones(len(D))][k]; s=np.sqrt(w[k].values)
    c=np.linalg.lstsq(A*s[:,None],(D[f'y{h}']-D.g)[k].values*s,rcond=None)[0]
    x=O[O.h==h]; r=lambda c:x.assign(e=(x[c]-x.y)**2).groupby('sid').e.mean()**.5; lo=x.y<70
    print(h,'pendiente %.2f media24h %.2f const %.1f'%tuple(c),'| niv3 mejora a niv en',(r('niv3')<r('niv')).sum(),'/39; ridge',(r('ridge')<r('niv')).sum(),'; niv vs ultimo valor',(r('niv')<x.assign(e=(x.g-x.y)**2).groupby('sid').e.mean()**.5).sum(),
      '| en <70: sesgo niv/niv3/ridge',*[round((x[m]-x.y)[lo].mean(),1) for m in('niv','niv3','ridge')],'| 68%% niv3 %.0f'%(x.niv3-x.y).abs().quantile(.68))
