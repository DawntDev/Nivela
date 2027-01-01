"""Construye orígenes de predicción causales. Uso: prep.py <data_root> <out.pkl>"""
import pandas as pd,numpy as np,glob,sys,re
from concurrent.futures import ProcessPoolExecutor
HS=[30,60,90,120,180,240]; LAGS=[5,10,15,20,25,30,45,60,75,90,120,150,180]
def ts(s): return pd.to_datetime(s,format='mixed',dayfirst=True,errors='coerce')
def mins(t): return ((t-pd.Timestamp('2015-01-01')).dt.total_seconds()/60).to_numpy(float)
def nivela(x,y,hs):
    """x: edad en min (<=0), y mg/dL. Copia de forecast.ts; None si no hay proyección."""
    n=len(x); f=n-1
    while f>0 and x[-1]-x[f-1]<=30 and x[f]-x[f-1]<=16: f-=1
    a=x[f:]-x[-1]; v=y[f:]
    if len(a)<3 or a[0]>-10: return None
    w=np.exp(a/9.0); W=w.sum(); mx=(w*a).sum()/W; my=(w*v).sum()/W
    s=np.clip((w*(a-mx)*(v-my)).sum()/(w*(a-mx)**2).sum(),-4,4); L=my-s*mx
    noise=np.sqrt((w*(v-L-s*a)**2).sum()/W); m=np.asarray(hs,float); k=np.exp(-m/5)
    val=v[-1]*k+L*(1-k)+s*40*(1-np.exp(-m/40)); mar=noise*(1-k)+18*m/30
    lo,hi=min(40,v[-1]),max(400,v[-1])
    return np.clip(val,lo,hi),np.clip(val-mar,lo,hi),np.clip(val+mar,lo,hi),s
def iob(m,td=240.,pk=75.):
    tau=pk*(1-pk/td)/(1-2*pk/td);a=2*tau/td;S=1/(1-a+(1+a)*np.exp(-td/tau))
    r=1-S*(1-a)*((m*m/(tau*td*(1-a))-m/tau-1)*np.exp(-m/tau)+1)
    return np.where((m<0),0,np.where(m>=td,0,np.clip(r,0,1)))
def cob(m): return np.where(m<0,0,np.clip(1-m/180,0,1))
def interp(t,g,q,maxgap=20):
    i=np.searchsorted(t,q); ok=(i>0)&(i<len(t)); i=np.clip(i,1,len(t)-1)
    r=np.interp(q,t,g); ex=t[i]==q
    return np.where((ok&(t[i]-t[i-1]<=maxgap))|(ex)|(t[i-1]==q),r,np.nan)
def subject(a):
    sid,t,g,bt,bd,ct,cd=a
    rng=np.random.default_rng(0); rows=[]; last=-1e9
    for i in range(3,len(t)):
        if t[i]-last<14: continue
        j=np.searchsorted(t,t[i]-31); 
        r=nivela(t[max(j-1,0):i+1],g[max(j-1,0):i+1],HS)
        if r is None: continue
        p25=nivela(t[max(j-1,0):i+1],g[max(j-1,0):i+1],[25,30])[0].min()
        last=t[i]; rows.append((i,r,p25))
    if len(rows)<300: return None
    if len(rows)>7000: # bloque contiguo, no muestreo suelto
        rows=rows[-7000:]
    ii=np.array([r[0] for r in rows]); T=t[ii]; G=g[ii]
    d={'sid':sid,'t':T,'g':G,'slope':[r[1][3] for r in rows],'p25':[r[2] for r in rows]}
    for k,h in enumerate(HS):
        d[f'niv{h}']=[r[1][0][k] for r in rows]; d[f'nlo{h}']=[r[1][1][k] for r in rows]; d[f'nhi{h}']=[r[1][2][k] for r in rows]
        d[f'y{h}']=interp(t,g,T+h)
    for l in LAGS: 
        q=T-l; k=np.searchsorted(t,q); d[f'l{l}']=interp(t,g,q)-G
    cs=np.r_[0,np.cumsum(g)]; c2=np.r_[0,np.cumsum(g*g)]; j=np.searchsorted(t,T-1440); n=ii+1-j
    m=(cs[ii+1]-cs[j])/n; d['m24']=m; d['sd24']=np.sqrt(np.maximum((c2[ii+1]-c2[j])/n-m*m,0))
    h=(T%1440)/1440*2*np.pi; d['hs'],d['hc'],d['hod']=np.sin(h),np.cos(h),(T%1440)/60
    dt=lambda e:T[:,None]-e[None,:]
    B=dt(bt) if len(bt) else np.full((len(T),1),-1e9); bd=bd if len(bt) else np.zeros(1)
    C=dt(ct) if len(ct) else np.full((len(T),1),-1e9); cd=cd if len(ct) else np.zeros(1)
    for nm,D,q,f in(('i',B,bd,iob),('c',C,cd,cob)):
        d[nm+'0']=(f(D)*q).sum(1)
        for h in HS: 
            d[f'{nm}use{h}']=((f(D)-f(np.where(D>=0,D+h,-1)))*q).sum(1)
            d[f'{nm}fut{h}']=(((D<0)&(D>=-h))*q).sum(1)
        d[nm+'1h']=(((D>=0)&(D<60))*q).sum(1); d[nm+'2h']=(((D>=60)&(D<180))*q).sum(1)
        P=np.where(D>=0,D,np.inf).min(1); d[nm+'since']=np.minimum(P,600)
    any_=lambda D,a,b:((D>=a)&(D<b)).any(1)
    d['logged']=any_(B,0,1440)&any_(C,0,1440)&any_(B,-720,0)&any_(C,-720,0)
    for H in(30,60,120,240,420):
        q=np.stack([interp(t,g,T+k) for k in range(15,H+1,15)],1); lo=np.searchsorted(t,T,'right'); hi=np.searchsorted(t,T+H,'right')
        mn=np.array([g[a:b].min() if b>a else np.nan for a,b in zip(lo,hi)])
        d[f'low{H}']=np.where(np.isnan(q).mean(1)>0.1,np.nan,(mn<70).astype(float))
    return pd.DataFrame(d)
def load(root):
    out=[]; u=glob.glob(root+'/uom/*/')[0]
    def ev(p,c):
        try: e=pd.read_csv(p,encoding='utf-8-sig')
        except FileNotFoundError: return np.array([]),np.array([])
        x=ts(e.iloc[:,0]); q=pd.to_numeric(e[c],errors='coerce'); k=x.notna()&(q>0); return mins(x[k]),q[k].to_numpy(float)
    for f in sorted(glob.glob(u+'Glucose Data/UoMGlucose*.csv')):
        i=re.search(r'(\d{4})\.csv',f)[1]; g=pd.read_csv(f,encoding='utf-8-sig')
        s=pd.DataFrame({'t':mins(ts(g.bg_ts)),'g':pd.to_numeric(g.value,errors='coerce')*18.016}).dropna(); s=s[s.g>=36]
        sp=s.groupby('t').g.agg(lambda v:v.max()-v.min()); dis=(sp>9).sum()
        s=s.groupby('t',as_index=False).g.mean().sort_values('t')
        if dis>50: print('UoM',i,'excluido: dos sensores a la vez,',dis,'minutos discrepantes'); continue
        out.append(('U'+i,s.t.to_numpy(),s.g.to_numpy(),*ev(u+f'Insulin Data/Bolus Data/UoMBolus{i}.csv','bolus_dose'),*ev(u+f'Nutrition Data/UoMNutrition{i}.csv','carbs_g')))
    for f in sorted(glob.glob(root+'/hupa/*/Preprocessed/*.csv')):
        g=pd.read_csv(f,sep=';'); v=g.glucose.to_numpy(float); t=mins(pd.to_datetime(g.time)); dd=np.abs(np.diff(v,2))>0.02
        ph=[dd[k::3].mean() for k in range(3)]; k=int(np.argmax(ph))
        if ph[k]<.7 or sorted(ph)[1]>.1: print('HUPA',f[-9:-4],'excluido: no se distinguen las lecturas reales'); continue
        ix=np.arange(k+1,len(v),3); e=lambda c,m:(t[g[c]>0],g[c][g[c]>0].to_numpy(float)*m)
        out.append(('H'+f[-9:-5],t[ix],v[ix],*e('bolus_volume_delivered',1),*e('carb_input',10)))
    return out
if __name__=='__main__':
    S=load(sys.argv[1])
    with ProcessPoolExecutor(12) as p: D=[d for d in p.map(subject,S) if d is not None]
    D=pd.concat(D,ignore_index=True); D.to_pickle(sys.argv[2])
    print(len(D),'orígenes',D.sid.nunique(),'personas; registrados',int(D.logged.sum()),D[D.logged].sid.nunique()); print(D.groupby('sid').agg(n=('g','size'),log=('logged','sum'),m=('g','mean')).round(0).T.to_string())
