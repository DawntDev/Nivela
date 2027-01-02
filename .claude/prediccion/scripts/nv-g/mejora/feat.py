import numpy as np,glob,os,sys
from concurrent.futures import ProcessPoolExecutor
LAG=[5,10,15,20,30,45,60,90,120];MEM=[3,4,6,9,14,20]
COL=["t","g","age","mean","sd"]+[f"s{m}" for m in MEM]+[f"l{m}" for m in MEM]+[f"n{m}" for m in MEM]+[f"d{l}" for l in LAG]+["y5","y10","y15","y20","y30"]
def one(f):
    t,g=np.loadtxt(f,delimiter=",").T;t=t/6e4;cs=np.r_[0,np.cumsum(g)];c2=np.r_[0,np.cumsum(g*g)];out=[];nxt=-1e18
    gap=np.r_[1e9,np.diff(t)]
    def at(x):
        k=np.searchsorted(t,x)
        if k<len(t) and t[k]==x:return g[k]
        if 0<k<len(t) and t[k]-t[k-1]<=20:return g[k-1]+(g[k]-g[k-1])*(x-t[k-1])/(t[k]-t[k-1])
        return np.nan
    def real(x):
        k=np.searchsorted(t,x);b=[(abs(t[j]-x),g[j]) for j in (k-1,k) if 0<=j<len(t) and abs(t[j]-x)<=2.5]
        return min(b,key=lambda q:q[0])[1] if b else np.nan
    for i in range(len(t)):
        n=t[i]
        if n<nxt:continue
        nxt=n+(.5 if f.endswith("TU.csv") else 14.5);a=i
        while a>0 and n-t[a-1]<=30 and gap[a]<=16:a-=1
        if i-a<2 or n-t[a]<10:continue
        x=t[a:i+1]-n;y=g[a:i+1];S=[];L=[];N=[]
        for m in MEM:
            w=np.exp(x/m);w/=w.sum();mx=w@x;my=w@y;s=np.clip((w@((x-mx)*(y-my)))/(w@(x-mx)**2),-4,4);l=my-s*mx
            S.append(s);L.append(l-y[-1]);N.append(np.sqrt(w@(y-l-s*x)**2))
        j=np.searchsorted(t,n-1440);k=i+1-j;mu=(cs[i+1]-cs[j])/k;sd=np.sqrt(max(0,(c2[i+1]-c2[j])/k-mu*mu))
        d=[];known=0
        for l in LAG:
            v=at(n-l)-g[i];known=known if np.isnan(v) else v;d.append(known)
        out.append([n,g[i],(n-t[0])/1440,mu,sd,*S,*L,*N,*d,*[real(n+h) for h in (5,10,15,20,30)]])
    return os.path.basename(f)[:-4],np.array(out)
if __name__=="__main__":
    with ProcessPoolExecutor(18) as p:R=dict(p.map(one,sorted(glob.glob(sys.argv[1]+"/*.csv"))))
    np.savez(sys.argv[2],cols=COL,**R);print(len(R),sum(map(len,R.values())))
