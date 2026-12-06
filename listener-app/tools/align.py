import json, re, subprocess, sys, math, glob, os
D = json.load(open(sys.argv[1])); files = sorted(glob.glob(sys.argv[2] + "/*.mp3")); outp = sys.argv[3]
def gaps(f, noise):
    err = subprocess.run(["ffmpeg","-nostats","-i",f,"-af",f"silencedetect=noise={noise}dB:d=0.1","-f","null","-"],capture_output=True,text=True).stderr
    st=[float(x) for x in re.findall(r"silence_start: ([\d.]+)",err)]; en=[float(x) for x in re.findall(r"silence_end: ([\d.]+)",err)]
    dur=float(re.findall(r"time=(\d+):(\d+):([\d.]+)",err)[-1][0])*0  # unused
    return list(zip(st,en))
def dur(f): return float(subprocess.check_output(["ffprobe","-v","error","-show_entries","format=duration","-of","csv=p=0",f]))
res=[]; report=[]
for ci,(ch,f) in enumerate(zip(D["chapters"],files)):
    L=ch["lines"]; n=len(L); T=dur(f)
    G=[g for g in gaps(f,-75)]
    # leading silence: first gap starting at ~0
    if G and G[0][0] < 0.05: lead=G.pop(0)[1]
    else: lead=0.0
    # trailing silence
    if G and G[-1][1] > T-0.3: tail=G.pop()[0]
    else: tail=T
    w=[max(4,len(l["t"]))/l["s"] for l in L]
    # need n-1 boundaries chosen from G (each line ends with a pause, final line's pause merges in tail)
    m=len(G); need=n-1
    if m<need: report.append((ch["title"],n,m,"TOO FEW")); 
    speech_total=(tail-lead)-sum(min(l["p"],0.8) for l in L[:-1])
    rate=speech_total/sum(w)
    INF=1e18
    # dp[k][j]: lines 0..k assigned, line k ends at gap j
    import numpy as np
    starts=[lead]+[g[1] for g in G]; ends=[g[0] for g in G]+[tail]
    gd=[g[1]-g[0] for g in G]
    dp=np.full((n,m+1),INF); bp=np.zeros((n,m+1),int)
    def cost(k,s,e,gj):
        d=e-s
        if d<=0.05: return INF
        c=math.log(d/(w[k]*rate))**2
        if gj is not None:
            exp=L[k]["p"]; c+= 2*max(0,exp-0.05-gd[gj])  # gap shorter than planned pause
            c+= -0.3*min(gd[gj],1.0)  # prefer long gaps
        return c
    for j in range(m):  # line 0 ends at gap j
        dp[0][j]=cost(0,lead,ends[j],j)
    for k in range(1,n):
        last = (k==n-1)
        for j in range(k, m+1):
            if last and j!=m: continue
            if not last and j==m: continue
            best=INF;bi=-1
            for i in range(max(k-1,0), j):
                if dp[k-1][i]>=INF: continue
                c=dp[k-1][i]+cost(k,starts[i+1],ends[j],None if last else j)
                if c<best: best=c;bi=i
            dp[k][j]=best;bp[k][j]=bi
    j=m; seq=[]
    for k in range(n-1,-1,-1):
        seq.append(j); j=bp[k][j]
    seq=seq[::-1]
    times=[]; prev_start=lead
    for k,j in enumerate(seq):
        e=ends[j]; times.append([round(prev_start,2),round(e,2)])
        if j<m: prev_start=starts[j+1]
    ratios=[ (t[1]-t[0])/(w[k]*rate) for k,t in enumerate(times)]
    bad=sum(1 for r in ratios if r<0.55 or r>1.8)
    report.append((ch["title"],n,m,round(float(dp[n-1][m]),2),bad))
    res.append({"title":ch["title"],"file":os.path.basename(f),"duration":round(T,2),"lines":[{"t":l["t"],"a":t[0],"b":t[1],"v":l["v"]} for l,t in zip(L,times)]})
json.dump({"title":D["title"],"chapters":res},open(outp,"w"),ensure_ascii=False)
for r in report: print(r)
