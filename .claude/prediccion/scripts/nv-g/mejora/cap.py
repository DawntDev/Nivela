import sys;sys.path.insert(0,sys.argv[2])
import numpy as np;from last import *
for te,tr,n in((NEW,UOM,"nuevas"),(UOM,NEW,"UOM")):
    w,c,Q,_=mk(tr);raw=lambda p,h:X(p)@q(h,c[15],c[30])
    def mono(th):
        def f(p,h):
            r=raw(p,h);lo=np.minimum.reduce([np.zeros(len(r))]+[raw(p,k) for k in range(5,h+1,5)]);return np.where(v(p,"s9")<=th,lo,r)
        return f
    for h in (15,20,30):
        o=rm(old,te,h);print(n,h,"antes %.2f | sin tope %.2f | tope actual %.2f"%(o.mean(),rm(raw,te,h).mean(),rm(Q,te,h).mean())," ".join("| nunca sube desde %.1f: %.2f (%d/%d)"%(t,rm(mono(t),te,h).mean(),(rm(mono(t),te,h)<o).sum(),len(te)) for t in(-1,-.5,-.3)),"| <70: "+" ".join("%.1f"%rm(f,te,h,lambda p:v(p,"g")<70).mean() for f in(old,raw,Q,mono(-1),mono(-.5))))
