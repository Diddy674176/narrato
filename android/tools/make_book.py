import json,sys,re,shutil,os
T=json.load(open(sys.argv[1])); L=json.load(open('lines.json')); out=sys.argv[2]
def nice(t):
    t=re.sub(r"^CHAPTER ([A-Z-]+)",lambda m:"Chapter "+"-".join(w.capitalize() for w in m.group(1).lower().split("-")),t)
    return {"PROLOGUE":"Prologue","EPILOGUE":"Epilogue"}.get(t,t)
chs=[]
for i,(c,lc) in enumerate(zip(T["chapters"],L["chapters"])):
    chs.append({"name":nice(c["title"]),"file":f"ch{i+1:02d}.mp3","duration":c["duration"],
      "lines":[{"t":l["t"],"a":l["a"],"b":l["b"],"p":ll["p"]} for l,ll in zip(c["lines"],lc["lines"])]})
json.dump({"title":T["title"],"chapters":chs},open(out+"/www/book.json","w"),ensure_ascii=False,separators=(",",":"))
src=sorted(os.listdir(sys.argv[3]))
for i,f in enumerate(src):
    d=f"{out}/audio/ch{i+1:02d}.mp3"
    if not os.path.exists(d): shutil.copy(os.path.join(sys.argv[3],f),d)
print(len(chs), os.path.getsize(out+"/www/book.json"))
