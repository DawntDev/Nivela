import pandas as pd,numpy as np,glob,sys,re
root=sys.argv[1]
u=glob.glob(root+'/uom/*/')[0]
def ts(s): return pd.to_datetime(s,format='mixed',dayfirst=True,errors='coerce')
for f in sorted(glob.glob(u+'Glucose Data/UoMGlucose*.csv')):
    i=re.search(r'(\d{4})\.csv',f)[1]
    g=pd.read_csv(f,encoding='utf-8-sig'); t=ts(g.bg_ts); v=pd.to_numeric(g.value,errors='coerce')
    d=t.sort_values().diff().dt.total_seconds()/60
    def ev(p,c):
        try:
            e=pd.read_csv(p,encoding='utf-8-sig'); x=ts(e.iloc[:,0]); return len(e),x.dt.date.nunique(),x.min().date(),x.max().date(),pd.to_numeric(e[c],errors='coerce').median()
        except Exception as z: return type(z).__name__
    print(i,len(g),'NaT',t.isna().sum(),'dup',t.duplicated().sum(),'step',d.median(),'days',t.dt.date.nunique(),t.min().date(),t.max().date(),'val',v.min(),v.median(),v.max(),'| bolus',ev(u+f'Insulin Data/Bolus Data/UoMBolus{i}.csv','bolus_dose'),'| carbs',ev(u+f'Nutrition Data/UoMNutrition{i}.csv','carbs_g'))
print()
for f in sorted(glob.glob(root+'/hupa/*/Preprocessed/*.csv')):
    g=pd.read_csv(f,sep=';'); t=pd.to_datetime(g.time); v=g.glucose.values
    dd=np.abs(np.diff(v,2))>0.02
    ph=[dd[k::3].mean().round(2) for k in range(3)]
    print(f[-9:-4],len(g),'step',t.diff().dt.total_seconds().median()/60,'days',t.dt.date.nunique(),'knots by phase',ph,'bolus/d',round((g.bolus_volume_delivered>0).sum()/t.dt.date.nunique(),1),'carb/d',round((g.carb_input>0).sum()/t.dt.date.nunique(),1),'g',v.min(),np.median(v),v.max())
