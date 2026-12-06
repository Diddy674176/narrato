import json, re, subprocess, sys, math, glob, os, difflib, numpy as np, sherpa_onnx
O="zero one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen seventeen eighteen nineteen".split()
TT="_ _ twenty thirty forty fifty sixty seventy eighty ninety".split()
def num2words(n):
    if n<20: return O[n]
    if n<100: return TT[n//10]+("" if n%10==0 else " "+O[n%10])
    if n<1000: return O[n//100]+" hundred"+("" if n%100==0 else " "+num2words(n%100))
    if n<1000000: return num2words(n//1000)+" thousand"+("" if n%1000==0 else " "+num2words(n%1000))
    return str(n)
M="/home/user/work/models/sherpa-onnx-whisper-tiny.en/"
rec=sherpa_onnx.OfflineRecognizer.from_whisper(encoder=M+"tiny.en-encoder.int8.onnx",decoder=M+"tiny.en-decoder.int8.onnx",tokens=M+"tiny.en-tokens.txt",num_threads=4)
D=json.load(open(sys.argv[1])); files=sorted(glob.glob(sys.argv[2]+"/*.mp3")); outp=sys.argv[3]
def norm(s):
    s=s.lower().replace("’","'")
    s=re.sub(r"\d+(?:,\d{3})*",lambda m:" "+num2words(int(m.group().replace(",","")))+" ",s)
    s=s.replace("-"," ")
    return re.sub(r"[^a-z ]"," ",s).split()
def gaps(f):
    err=subprocess.run(["ffmpeg","-nostats","-i",f,"-af","silencedetect=noise=-75dB:d=0.1","-f","null","-"],capture_output=True,text=True).stderr
    st=[float(x) for x in re.findall(r"silence_start: ([\d.]+)",err)]; en=[float(x) for x in re.findall(r"silence_end: ([\d.]+)",err)]
    return list(zip(st,en))
res=json.load(open(outp))["chapters"] if os.path.exists(outp) else [];report=[]
for ci,(ch,f) in enumerate(zip(D["chapters"],files)):
    if ci<len(res): continue
    L=ch["lines"]; n=len(L)
    pcm=np.frombuffer(subprocess.check_output(["ffmpeg","-v","error","-i",f,"-ac","1","-ar","16000","-f","s16le","-"]),np.int16).astype(np.float32)/32768
    T=len(pcm)/16000
    G=gaps(f)
    lead=G.pop(0)[1] if G and G[0][0]<0.05 else 0.0
    tail=G.pop()[0] if G and G[-1][1]>T-0.3 else T
    m=len(G)
    starts=[lead]+[g[1] for g in G]; ends=[g[0] for g in G]+[tail]; gd=[g[1]-g[0] for g in G]
    # transcribe each segment
    streams=[];segidx=[]
    for s_,e_ in zip(starts,ends):
        pieces=[]; a=s_
        while a<e_-0.05:
            b=min(e_,a+28); st=rec.create_stream(); st.accept_waveform(16000,pcm[int(a*16000):int(b*16000)]); streams.append(st); pieces.append(len(streams)-1); a=b
        segidx.append(pieces)
    rec.decode_streams(streams)
    segw=[sum((norm(streams[p].result.text) for p in ps),[]) for ps in segidx]
    refw=[norm(l["t"]) for l in L]
    w=[max(4,len(l["t"]))/l["s"] for l in L]
    speech=(tail-lead)-sum(min(l["p"],0.8) for l in L[:-1]); rate=speech/sum(w)
    INF=1e18; SPAN=12
    dp=np.full((n,m+1),INF); bp=np.full((n,m+1),-2,int)
    def cost(k,i,j,last):  # line k covers segments i+1..j (i=-1 -> from start)
        d=ends[j]-starts[i+1]
        if d<=0.05: return INF
        hyp=sum(segw[i+1:j+1],[])
        sim=difflib.SequenceMatcher(None,hyp,refw[k],autojunk=False).ratio() if (hyp or refw[k]) else 1
        c=4*(1-sim)+0.3*math.log(d/(w[k]*rate))**2
        if not last: c+=2*max(0,L[k]["p"]-0.05-gd[j])
        return c
    for j in range(min(m,SPAN)): dp[0][j]=cost(0,-1,j,False) if n>1 else INF
    if n==1: dp[0][m]=cost(0,-1,m,True)
    for k in range(1,n):
        last=k==n-1
        for j in ([m] if last else range(k,m)):
            best=INF;bi=-2
            for i in range(max(k-1,j-SPAN),j):
                if dp[k-1][i]>=INF: continue
                c=dp[k-1][i]+cost(k,i,j,last)
                if c<best: best,bi=c,i
            dp[k][j]=best;bp[k][j]=bi
    j=m;seq=[]
    for k in range(n-1,-1,-1): seq.append(j); j=bp[k][j]
    seq=seq[::-1]
    times=[];prev=-1;low=0
    for k,j in enumerate(seq):
        times.append([round(starts[prev+1],2),round(ends[j],2)])
        hyp=sum(segw[prev+1:j+1],[]); sim=difflib.SequenceMatcher(None,hyp,refw[k],autojunk=False).ratio() if hyp else 0
        if sim<0.5: low+=1
        prev=j
    report.append((ci,ch["title"],n,m,low)); print(report[-1],flush=True)
    res.append({"title":ch["title"],"file":os.path.basename(f),"duration":round(T,2),"lines":[{"t":l["t"],"a":t[0],"b":t[1],"p":l["p"]} for l,t in zip(L,times)]})
    json.dump({"title":D["title"],"chapters":res},open(outp,"w"),ensure_ascii=False)
