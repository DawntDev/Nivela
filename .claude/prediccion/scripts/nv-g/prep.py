import pandas as pd,numpy as np,glob,sys,os
from concurrent.futures import ProcessPoolExecutor
K=18.0182;D,O=sys.argv[1:3]
def save(pid,t,g,dev):
    d=pd.DataFrame({"t":t,"g":g,"dev":dev}).dropna(subset=["t","g"]);d=d[(d.g>=36)&(d.g<=600)]
    d=d.groupby(["dev","t"],as_index=False).g.mean().sort_values("t")
    o=d.groupby("dev").t.agg(["min","max","count"])
    both=d.t.duplicated().sum()
    d=d.drop_duplicates("t")
    ms=(d.t.astype("datetime64[ms]").astype("int64")).to_numpy()
    step=np.diff(ms)/6e4;v,c=np.unique(np.round(step),return_counts=True)
    if len(d)>1500: pd.DataFrame({"ms":ms,"g":d.g.round(3)}).to_csv(f"{O}/{pid}.csv",index=False,header=False)
    return f"{pid} n={len(d)} días={(ms[-1]-ms[0])/864e5:.0f} con_datos={len(np.unique(ms//86400000))} paso={v[np.argmax(c)]:.0f} ({c.max()/c.sum():.0%}) a_la_vez={both} "+" | ".join(f"{k}:{r['min']:%y-%m-%d}..{r['max']:%y-%m-%d} {r['count']}" for k,r in o.iterrows())
def one(a):
    k,f=a
    if k=="b":
        d=pd.read_csv(f,usecols=["timestamp","bg","device"]).dropna(subset=["bg"])
        return save("B"+os.path.basename(f)[1:3],pd.to_datetime(d.timestamp,format="mixed"),d.bg*K,d.device.fillna("?"))
    if k=="u":
        d=pd.read_csv(f,encoding="utf-8-sig");t=pd.to_datetime(d.bg_ts,format="mixed",dayfirst=True,errors="coerce");v=pd.to_numeric(d.value,errors="coerce")*K
        sp=pd.DataFrame({"t":t,"v":v}).groupby("t").v.agg(lambda q:q.max()-q.min())
        if (sp>9).sum()>50: return f"U{f[-8:-4]} fuera: dos sensores a la vez ({(sp>9).sum()})"
        return save("U"+f[-8:-4],t,v,"UoM")
    d=pd.read_csv(f);return save("T1G",pd.to_datetime(d.date,format="mixed"),d.sgv,"T1G")
if __name__=="__main__":
    fs=[("b",f) for f in sorted(glob.glob(D+"/bris/*/device_data/processed_state/P*.csv"))]+[("u",f) for f in sorted(glob.glob(D+"/uom/*/Glucose Data/UoMGlucose*.csv"))]+[("t",D+"/t1g.csv")]
    with ProcessPoolExecutor(12) as p: print("\n".join(p.map(one,fs)))
