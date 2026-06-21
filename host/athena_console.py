#!/usr/bin/env python3
"""
Athena Console — human-in-the-loop bridge between the user and the AI sandbox.
- Live view of the AI's headless workspace (MJPEG from the harness)
- AI narrates each step (chat + browser TTS)
- AI can ask_user for input/approval and waits for the answer
- User prompts by text or voice (voice -> Azure transcription)
"""
import os, io, json, time, queue, base64, threading, subprocess, urllib.request
from flask import Flask, request, Response, jsonify
from PIL import Image

# ---- config ----
def env(k):
    for line in open(os.path.expanduser("~/.athena_aoai.env")):
        if line.startswith(k+"="): return line.split("=",1)[1].strip()
    return os.environ.get(k,"")

ENDPOINT=env("AOAI_ENDPOINT").rstrip("/"); KEY=env("AOAI_KEY"); DEPLOY=env("AOAI_DEPLOYMENT")
TEP=env("TRANSCRIBE_ENDPOINT").rstrip("/"); TKEY=env("TRANSCRIBE_KEY"); TDEP=env("TRANSCRIBE_DEPLOYMENT")
APIVER="2025-04-01-preview"
DISP=open("/tmp/athena_disp").read().strip()
ADB=os.path.expanduser("~/aosp/out/host/linux-x86/bin/adb")
W,H=720,1280

app=Flask(__name__)
events=queue.Queue()        # -> browser (SSE)
inbox=queue.Queue()         # <- browser (goals / answers)
state={"running":False,"awaiting":False}

def emit(kind,text): events.put({"kind":kind,"text":text,"t":round(time.time(),1)})

# ---- device / model ----
def grab():
    return urllib.request.urlopen("http://localhost:8080/frame",timeout=10).read()

def gpt(frame, goal, history):
    b64=base64.b64encode(frame).decode()
    sys_p=f"""You are Athena, an AI operating an Android phone HEADLESSLY for the user by looking at screenshots.
Screen is {W}x{H}px. Decide the SINGLE next action toward the goal. Output ONLY JSON:
{{"narration":"<friendly 1st-person sentence of what you're doing/seeing, for the user>","action":"tap|swipe|text|back|wait|ask_user|done","x":<int>,"y":<int>,"x2":<int>,"y2":<int>,"text":"<for text action OR your question for ask_user>"}}
Rules:
- tap x,y. swipe x,y->x2,y2 (scroll down = swipe from lower y to higher y). text types into the focused field. back. wait (downloads). done (goal met).
- ask_user: when you need the user's decision/approval/info you can't get from the screen (which option, credentials, or BEFORE any risky/irreversible action like installing, purchasing, sending, deleting). Put the question in "text".
- Lists scroll; required items may be below the fold — scroll to check before deciding a screen is complete. If told your last action had no effect, don't repeat it.
Only JSON."""
    body={"messages":[{"role":"system","content":sys_p},
        {"role":"user","content":[
            {"type":"text","text":f"GOAL: {goal}\nNotes: {history or 'none'}\nNext action?"},
            {"type":"image_url","image_url":{"url":f"data:image/jpeg;base64,{b64}"}}]}],
        "max_completion_tokens":800}
    url=f"{ENDPOINT}/openai/deployments/{DEPLOY}/chat/completions?api-version={APIVER}"
    req=urllib.request.Request(url,data=json.dumps(body).encode(),
        headers={"Content-Type":"application/json","api-key":KEY})
    out=json.load(urllib.request.urlopen(req,timeout=120))
    t=out["choices"][0]["message"]["content"]; a,b=t.find("{"),t.rfind("}")
    return json.loads(t[a:b+1])

def diff(a,b):
    try:
        ia=Image.open(io.BytesIO(a)).convert("L").resize((90,160)).tobytes()
        ib=Image.open(io.BytesIO(b)).convert("L").resize((90,160)).tobytes()
        return sum(abs(ia[i]-ib[i]) for i in range(len(ia)))/len(ia)
    except: return 999

def inject(act):
    a=act.get("action")
    if a=="tap": subprocess.run([ADB,"shell","input","-d",DISP,"tap",str(act["x"]),str(act["y"])])
    elif a=="swipe": subprocess.run([ADB,"shell","input","-d",DISP,"swipe",str(act["x"]),str(act["y"]),str(act["x2"]),str(act["y2"]),"350"])
    elif a=="text": subprocess.run([ADB,"shell","input","-d",DISP,"text",act["text"].replace(" ","%s")])
    elif a=="back": subprocess.run([ADB,"shell","input","-d",DISP,"keyevent","4"])
    elif a=="wait": time.sleep(4)

# ---- agent task ----
def run_task(goal):
    state["running"]=True
    emit("status",f"🎯 Goal: {goal}")
    history=[]
    for step in range(1,40):
        try: frame=grab()
        except Exception as e: emit("status",f"⚠️ can't see screen: {e}"); break
        try: act=gpt(frame,goal," | ".join(history[-6:]))
        except Exception as e: emit("status",f"⚠️ model error: {e}"); break
        emit("ai",act.get("narration") or act.get("action"))
        a=act.get("action")
        if a=="done":
            emit("status","✅ Done."); break
        if a=="ask_user":
            q=act.get("text","I need your input.")
            emit("ask",q); state["awaiting"]=True
            ans=inbox.get(); state["awaiting"]=False         # block for the answer
            emit("user",ans)
            history.append(f"[asked: {q}] [user answered: {ans}]"); continue
        inject(act); time.sleep(1.6)
        try:
            after=grab(); d=diff(frame,after)
        except: d=999
        note=f"{a}({act.get('x','')},{act.get('y','')}{act.get('text','')})"
        if a=="tap" and d<2.0:
            subprocess.run([ADB,"shell","input","-d",DISP,"swipe","360","950","360","350","400"]); time.sleep(1)
            note+=" [no effect; auto-scrolled]"; emit("ai","That didn't change anything — scrolling to look for more.")
        history.append(note)
    state["running"]=False
    emit("idle","")

def worker():
    while True:
        msg=inbox.get()
        if not state["running"]:
            run_task(msg)
        # if running, inbox items are consumed by ask_user's inbox.get()

threading.Thread(target=worker,daemon=True).start()

# ---- voice transcription ----
def transcribe(audio_bytes, filename="audio.webm"):
    url=f"{TEP}/openai/deployments/{TDEP}/audio/transcriptions?api-version=2025-03-01-preview"
    boundary="----athena"+str(int(time.time()))
    parts=[]
    parts.append(f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"{filename}\"\r\nContent-Type: audio/webm\r\n\r\n".encode())
    parts.append(audio_bytes); parts.append(f"\r\n--{boundary}--\r\n".encode())
    body=b"".join(parts)
    req=urllib.request.Request(url,data=body,headers={"api-key":TKEY,"Content-Type":f"multipart/form-data; boundary={boundary}"})
    out=json.load(urllib.request.urlopen(req,timeout=60))
    return out.get("text","")

# ---- routes ----
@app.route("/")
def index(): return Response(HTML,mimetype="text/html")

@app.route("/events")
def sse():
    def gen():
        emit("status","🟢 Console connected. Type or speak a goal.")
        while True:
            ev=events.get(); yield f"data: {json.dumps(ev)}\n\n"
    return Response(gen(),mimetype="text/event-stream")

@app.route("/prompt",methods=["POST"])
def prompt():
    txt=(request.json or {}).get("text","").strip()
    if txt: inbox.put(txt)
    return jsonify(ok=True,awaiting=state["awaiting"],running=state["running"])

@app.route("/disp")
def disp(): return DISP

@app.route("/transcribe",methods=["POST"])
def tr():
    try: return jsonify(text=transcribe(request.get_data()))
    except Exception as e: return jsonify(text="",error=str(e)),200

HTML=open(os.path.expanduser("~/athena_console.html")).read()

if __name__=="__main__":
    app.run(host="0.0.0.0",port=8090,threaded=True)
