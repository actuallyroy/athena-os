#!/usr/bin/env python3
"""
Athena execution agent (Phase-1 demo) — with scroll reflex.
Loop: capture off-screen display -> GPT-5.5 vision decides next touch action -> inject -> repeat.
If a tap produces NO visible change, auto-scroll to reveal off-screen content and tell the model.
"""
import os, sys, json, base64, subprocess, time, io, urllib.request
from PIL import Image

ENDPOINT = os.environ["AOAI_ENDPOINT"].rstrip("/")
KEY = os.environ["AOAI_KEY"]
DEPLOY = os.environ["AOAI_DEPLOYMENT"]
APIVER = "2025-04-01-preview"
DISP = open("/tmp/athena_disp").read().strip()
W, H = 720, 1280
ADB = os.path.expanduser("~/aosp/out/host/linux-x86/bin/adb")
EVID = os.path.expanduser("~/Athena-OS/docs/research/phase1a-evidence")

GOAL = sys.argv[1] if len(sys.argv) > 1 else "Open the Settings tab."
MAX_STEPS = int(sys.argv[2]) if len(sys.argv) > 2 else 8

SYSTEM = f"""You are Athena, an AI operating an Android phone by LOOKING at screenshots and choosing touch actions.
The screen image is {W}x{H} pixels. Coordinates are in that pixel space (x:0-{W}, y:0-{H}).
Each turn you get the current screenshot. Decide the SINGLE next action toward the goal.
Respond with ONLY a JSON object, no prose, no markdown:
{{"reasoning":"<one short sentence>","action":"tap|swipe|text|back|wait|done","x":<int>,"y":<int>,"x2":<int>,"y2":<int>,"text":"<string>"}}
- tap: needs x,y. swipe: needs x,y(start) and x2,y2(end) -- to SCROLL DOWN use a swipe from a lower y to a higher y position (e.g. x=360,y=900 -> x2=360,y2=300). text: types into focused field. back: go back. wait: pause for a download/install. done: goal achieved.
IMPORTANT:
- Lists/forms can SCROLL. Required items, buttons, or ungranted permissions may be BELOW the visible area. If a screen looks almost-complete but an action button seems inactive, SCROLL DOWN to check for items you cannot see yet.
- If a message says your last action had NO EFFECT, do NOT repeat it. The view was auto-scrolled; look for newly revealed content.
- If a download/install is in progress, use "wait".
Only output the JSON."""


def grab():
    raw = urllib.request.urlopen("http://localhost:8080/frame", timeout=10).read()
    return raw


def diff(a, b):
    """mean abs grayscale difference (0..255) between two JPEG frames."""
    try:
        ia = Image.open(io.BytesIO(a)).convert("L").resize((90, 160))
        ib = Image.open(io.BytesIO(b)).convert("L").resize((90, 160))
        pa, pb = ia.tobytes(), ib.tobytes()
        tot = sum(abs(pa[i] - pb[i]) for i in range(len(pa)))
        return tot / len(pa)
    except Exception:
        return 999.0


def ask(jpg, history):
    b64 = base64.b64encode(jpg).decode()
    msgs = [{"role": "system", "content": SYSTEM},
            {"role": "user", "content": [
                {"type": "text", "text": f"GOAL: {GOAL}\nNotes/history: {history or 'none'}\nWhat is the single next action?"},
                {"type": "image_url", "image_url": {"url": f"data:image/jpeg;base64,{b64}"}}]}]
    body = {"messages": msgs, "max_completion_tokens": 800}
    url = f"{ENDPOINT}/openai/deployments/{DEPLOY}/chat/completions?api-version={APIVER}"
    req = urllib.request.Request(url, data=json.dumps(body).encode(),
                                headers={"Content-Type": "application/json", "api-key": KEY})
    out = json.load(urllib.request.urlopen(req, timeout=120))
    txt = out["choices"][0]["message"]["content"]
    a, b = txt.find("{"), txt.rfind("}")
    return json.loads(txt[a:b + 1])


def inject(act):
    a = act.get("action")
    if a == "tap":
        subprocess.run([ADB, "shell", "input", "-d", DISP, "tap", str(act["x"]), str(act["y"])])
    elif a == "swipe":
        subprocess.run([ADB, "shell", "input", "-d", DISP, "swipe",
                        str(act["x"]), str(act["y"]), str(act["x2"]), str(act["y2"]), "350"])
    elif a == "text":
        subprocess.run([ADB, "shell", "input", "-d", DISP, "text", act["text"].replace(" ", "%s")])
    elif a == "back":
        subprocess.run([ADB, "shell", "input", "-d", DISP, "keyevent", "4"])
    elif a == "wait":
        time.sleep(4.0)


def scroll_down():
    subprocess.run([ADB, "shell", "input", "-d", DISP, "swipe", "360", "950", "360", "350", "400"])


def main():
    print(f"=== ATHENA AGENT (scroll-reflex) ===\nGOAL: {GOAL}\ndisplay={DISP} model={DEPLOY}\n")
    history = []
    for step in range(1, MAX_STEPS + 1):
        before = grab()
        open(f"{EVID}/agent_step{step}.jpg", "wb").write(before)
        try:
            act = ask(before, " | ".join(history[-6:]))
        except Exception as e:
            print(f"[step {step}] model error: {e}"); break
        a = act.get("action")
        print(f"[step {step}] {act.get('reasoning','')} -> {a} {act.get('x','')},{act.get('y','')} {act.get('text','')}")
        if a == "done":
            print("\n*** GOAL ACHIEVED (agent says done) ***"); break
        inject(act)
        time.sleep(1.8)
        after = grab()
        d = diff(before, after)
        note = f"{a}({act.get('x','')},{act.get('y','')}{act.get('text','')})"
        # scroll reflex: a tap that changed nothing -> auto-scroll, tell the model
        if a == "tap" and d < 2.0:
            scroll_down()
            time.sleep(1.2)
            note += " had NO EFFECT (screen unchanged); auto-scrolled down to reveal more"
            print(f"          ^ no-op (diff={d:.2f}); auto-scrolled down")
        history.append(note)
    open(f"{EVID}/agent_step99.jpg", "wb").write(grab())
    print(f"\nfinal frame -> {EVID}/agent_step99.jpg")


if __name__ == "__main__":
    main()
