import numpy as np,json,subprocess,sys
sys.path.insert(0,'.'); from prep import nivela
r=np.random.default_rng(1); W=[]
for _ in range(600):
    st=r.choice([1,5,15]); n=r.integers(3,14); x=np.cumsum(np.r_[0,np.full(n,st)+(r.random(n)<.05)*r.integers(0,20,n)]).astype(float); W.append((x.tolist(),np.clip(130+np.cumsum(r.normal(r.normal(0,4),4,n+1)),41,399).tolist()))
js="import {forecast} from '%s';import fs from 'fs';const W=JSON.parse(fs.readFileSync(0,'utf8'));console.log(JSON.stringify(W.map(([x,y])=>{const f=forecast(x.map((t,i)=>({timestamp:t*60000,mgdl:y[i]})));return f.length?[f[6].mgdl,f[6].low,f[6].high]:null})))"%sys.argv[1]
o=json.loads(subprocess.run(['node','--experimental-strip-types','--no-warnings','--input-type=module','-e',js],input=json.dumps(W),capture_output=True,text=True,check=True).stdout)
m=0;k=0
for (x,y),q in zip(W,o):
    p=nivela(np.array(x),np.array(y),[30]); assert (p is None)==(q is None)
    if q: k+=1; m=max(m,*[abs(p[i][0]-q[i]) for i in range(3)])
print('paridad con forecast.ts:',k,'proyecciones y',600-k,'vacías, diferencia máxima',m)
