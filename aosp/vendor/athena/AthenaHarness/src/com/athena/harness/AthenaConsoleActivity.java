package com.athena.harness;

import android.app.Activity;
import android.app.ActivityOptions;
import android.content.ComponentName;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.hardware.input.InputManager;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.speech.RecognizerIntent;
import android.speech.tts.TextToSpeech;
import android.text.method.ScrollingMovementMethod;
import android.util.Base64;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.util.Locale;
import java.util.concurrent.SynchronousQueue;

/**
 * Athena Console — the on-device, AI-native assistant.
 * EVERYTHING runs on the phone: it creates a hidden workspace (virtual display),
 * launches a target app off-screen, captures its frames, calls the LLM DIRECTLY
 * from the device to decide actions, injects them, narrates to a native chat UI,
 * and takes text or voice input. No adb, no host, no browser.
 */
public class AthenaConsoleActivity extends Activity {
    static final String TAG = "Athena";
    static final int W = 720, H = 1280, DPI = 320;
    static final int VOICE_REQ = 7001;

    // LLM config (provisioned to the device; later replaced by a local model)
    String apiEndpoint = "", apiKey = "", apiDeployment = "gpt-5.5-1";
    final String apiVersion = "2025-04-01-preview";

    DisplayManager dm;
    ImageReader reader;
    VirtualDisplay vd;
    int wsDisplayId = -1;
    volatile byte[] latestJpeg;
    volatile Bitmap latestBitmap;

    HandlerThread capThread, agentThread;
    Handler capHandler, agentHandler;
    Handler ui;
    TextToSpeech tts;

    ImageView preview;
    LinearLayout chat;
    ScrollView chatScroll;
    EditText input;

    // when the agent is waiting for the user's answer, the typed text is handed over here
    final SynchronousQueue<String> answerBox = new SynchronousQueue<>();
    volatile boolean awaitingUser = false;
    volatile boolean taskRunning = false;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        ui = new Handler(Looper.getMainLooper());
        loadConfig();
        buildUi();

        tts = new TextToSpeech(this, status -> {});
        capThread = new HandlerThread("athena-cap"); capThread.start();
        capHandler = new Handler(capThread.getLooper());
        agentThread = new HandlerThread("athena-agent"); agentThread.start();
        agentHandler = new Handler(agentThread.getLooper());

        dm = getSystemService(DisplayManager.class);
        startWorkspace();
        narrate("Athena online. I run entirely on this device. Tell me what to do — by text or the mic.");
        maybeGoalFromIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        maybeGoalFromIntent(intent);
    }

    private void maybeGoalFromIntent(Intent intent) {
        if (intent == null) return;
        String g = intent.getStringExtra("goal");
        if (g != null && !g.trim().isEmpty()) {
            final String goal = g.trim();
            ui.postDelayed(() -> { userMsg(goal); agentHandler.post(() -> runTask(goal)); }, 1500);
        }
    }

    // ---------- config ----------
    private void loadConfig() {
        try {
            File f = new File("/data/local/tmp/athena.conf");
            if (f.exists()) {
                BufferedReader r = new BufferedReader(new FileReader(f));
                String line;
                while ((line = r.readLine()) != null) {
                    int eq = line.indexOf('=');
                    if (eq < 0) continue;
                    String k = line.substring(0, eq).trim(), v = line.substring(eq + 1).trim();
                    if (k.equals("AOAI_ENDPOINT")) apiEndpoint = v;
                    else if (k.equals("AOAI_KEY")) apiKey = v;
                    else if (k.equals("AOAI_DEPLOYMENT")) apiDeployment = v;
                }
                r.close();
            }
        } catch (Throwable t) { /* runs with empty config -> will report */ }
    }

    // ---------- UI ----------
    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0b0f17"));

        TextView header = new TextView(this);
        header.setText("  ⬡ Athena");
        header.setTextColor(Color.WHITE); header.setTextSize(18);
        header.setPadding(24, 24, 24, 16);
        root.addView(header, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0));

        // live workspace preview
        preview = new ImageView(this);
        preview.setBackgroundColor(Color.BLACK);
        preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        root.addView(preview, lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 3));

        TextView cap = new TextView(this);
        cap.setText("  ● live — Athena's hidden workspace");
        cap.setTextColor(Color.parseColor("#64748b")); cap.setTextSize(11);
        cap.setPadding(20, 6, 20, 6);
        root.addView(cap, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0));

        // chat
        chatScroll = new ScrollView(this);
        chat = new LinearLayout(this); chat.setOrientation(LinearLayout.VERTICAL);
        chat.setPadding(16, 8, 16, 8);
        chatScroll.addView(chat);
        root.addView(chatScroll, lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 4));

        // input row
        LinearLayout bar = new LinearLayout(this); bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setPadding(12, 8, 12, 16);
        Button mic = new Button(this); mic.setText("🎤");
        mic.setOnClickListener(v -> startVoice());
        input = new EditText(this);
        input.setHint("Tell Athena what to do…");
        input.setTextColor(Color.WHITE); input.setHintTextColor(Color.parseColor("#64748b"));
        Button send = new Button(this); send.setText("Send");
        send.setOnClickListener(v -> onUserSubmit());
        bar.addView(mic, lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0));
        bar.addView(input, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        bar.addView(send, lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0));
        root.addView(bar, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0));

        setContentView(root);
    }

    private LinearLayout.LayoutParams lp(int w, int h, float weight) {
        return new LinearLayout.LayoutParams(w, h, weight);
    }

    private void bubble(String who, String text, int color) {
        ui.post(() -> {
            TextView t = new TextView(this);
            t.setText(text);
            t.setTextColor(Color.WHITE); t.setTextSize(14);
            t.setPadding(16, 12, 16, 12);
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            p.topMargin = 8;
            p.gravity = who.equals("you") ? Gravity.END : Gravity.START;
            t.setLayoutParams(p);
            t.setBackgroundColor(color);
            chat.addView(t);
            chatScroll.post(() -> chatScroll.fullScroll(View.FOCUS_DOWN));
        });
    }

    void narrate(String s) { android.util.Log.i(TAG, "[ai] " + s); bubble("athena", s, Color.parseColor("#0f1b30")); speak(s); }
    void ask(String s)     { android.util.Log.i(TAG, "[ask] " + s); bubble("athena", "❓ " + s, Color.parseColor("#2a1f06")); speak(s); }
    void userMsg(String s) { android.util.Log.i(TAG, "[you] " + s); bubble("you", s, Color.parseColor("#06281c")); }
    void status(String s)  { android.util.Log.i(TAG, "[sys] " + s); bubble("sys", s, Color.parseColor("#0e1422")); }

    void speak(String s) { try { if (tts != null) tts.speak(s, TextToSpeech.QUEUE_ADD, null, "a"); } catch (Throwable t) {} }

    // ---------- workspace (hidden display + capture) ----------
    private void startWorkspace() {
        reader = ImageReader.newInstance(W, H, PixelFormat.RGBA_8888, 3);
        reader.setOnImageAvailableListener(this::onFrame, capHandler);
        int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
                | DisplayManager.VIRTUAL_DISPLAY_FLAG_TRUSTED;
        vd = dm.createVirtualDisplay("athena-ws", W, H, DPI, reader.getSurface(), flags);
        wsDisplayId = vd.getDisplay().getDisplayId();
        // default workspace app
        launchOnWorkspace("org.fdroid.fdroid", "org.fdroid.fdroid.views.main.MainActivity");
    }

    void launchOnWorkspace(String pkg, String act) {
        try {
            ActivityOptions opts = ActivityOptions.makeBasic();
            opts.setLaunchDisplayId(wsDisplayId);
            Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                    .setComponent(new ComponentName(pkg, act))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
            startActivity(i, opts.toBundle());
        } catch (Throwable t) { status("couldn't launch " + pkg + ": " + t); }
    }

    private void onFrame(ImageReader r) {
        Image img = null;
        try {
            img = r.acquireLatestImage();
            if (img == null) return;
            Image.Plane pl = img.getPlanes()[0];
            ByteBuffer buf = pl.getBuffer();
            int ps = pl.getPixelStride(), rs = pl.getRowStride();
            int padW = rs / ps;
            Bitmap full = Bitmap.createBitmap(padW, H, Bitmap.Config.ARGB_8888);
            buf.rewind(); full.copyPixelsFromBuffer(buf);
            Bitmap crop = (padW > W) ? Bitmap.createBitmap(full, 0, 0, W, H) : full;
            latestBitmap = crop;
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            crop.compress(Bitmap.CompressFormat.JPEG, 70, bos);
            latestJpeg = bos.toByteArray();
            if (full != crop) full.recycle();
            ui.post(() -> { if (latestBitmap != null && !latestBitmap.isRecycled()) preview.setImageBitmap(latestBitmap); });
        } catch (Throwable t) {
        } finally { if (img != null) img.close(); }
    }

    // ---------- user input ----------
    private void onUserSubmit() {
        String t = input.getText().toString().trim();
        if (t.isEmpty()) return;
        input.setText("");
        userMsg(t);
        if (awaitingUser) {
            try { answerBox.offer(t); } catch (Throwable ig) {}
            return;
        }
        if (taskRunning) { status("(busy — finishing current task)"); return; }
        agentHandler.post(() -> runTask(t));
    }

    private void startVoice() {
        try {
            Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault());
            startActivityForResult(i, VOICE_REQ);
        } catch (Throwable t) { status("voice unavailable: " + t); }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == VOICE_REQ && res == RESULT_OK && data != null) {
            java.util.ArrayList<String> r = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
            if (r != null && !r.isEmpty()) { input.setText(r.get(0)); onUserSubmit(); }
        }
    }

    // ---------- the on-device agent loop ----------
    private void runTask(String goal) {
        taskRunning = true;
        status("🎯 " + goal);
        if (apiKey.isEmpty()) { status("⚠️ no LLM key provisioned (/data/local/tmp/athena.conf)"); taskRunning = false; return; }
        String history = "";
        try {
            for (int step = 0; step < 30; step++) {
                byte[] frame = latestJpeg;
                if (frame == null) { Thread.sleep(500); continue; }
                JSONObject act;
                try { act = callLLM(goal, frame, history); }
                catch (Throwable t) { status("⚠️ model error: " + t); break; }

                String narration = act.optString("narration", act.optString("action"));
                String action = act.optString("action");
                narrate(narration);

                if (action.equals("done")) { status("✅ Done."); break; }
                if (action.equals("ask_user")) {
                    String q = act.optString("text", "I need your input.");
                    ask(q);
                    awaitingUser = true;
                    String ans = answerBox.take();      // blocks until the user replies
                    awaitingUser = false;
                    history += " [asked:" + q + " answered:" + ans + "]";
                    continue;
                }
                injectAction(act);
                Thread.sleep(1600);
                history += " " + action + "(" + act.optInt("x") + "," + act.optInt("y") + ")";
                if (history.length() > 600) history = history.substring(history.length() - 600);
            }
        } catch (InterruptedException ie) {
        } catch (Throwable t) { status("⚠️ " + t); }
        taskRunning = false;
    }

    private JSONObject callLLM(String goal, byte[] jpeg, String history) throws Exception {
        String b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP);
        String sys = "You are Athena, an on-device AI operating this Android phone HEADLESSLY for the user by "
                + "looking at screenshots. Screen is " + W + "x" + H + "px. Decide the SINGLE next action toward the goal. "
                + "Output ONLY JSON: {\"narration\":\"<friendly first-person sentence for the user>\",\"action\":"
                + "\"tap|swipe|text|back|wait|ask_user|done\",\"x\":int,\"y\":int,\"x2\":int,\"y2\":int,\"text\":\"...\"}. "
                + "tap x,y. swipe x,y->x2,y2 (scroll down = swipe lower y to higher y). text types into focused field. "
                + "ask_user: when you need a decision/approval or info not on screen, or BEFORE anything risky "
                + "(install/buy/send/delete) — put the question in text. Lists scroll; check below the fold before deciding a screen is done. Only JSON.";

        JSONArray content = new JSONArray();
        content.put(new JSONObject().put("type", "text").put("text",
                "GOAL: " + goal + "\nNotes: " + (history.isEmpty() ? "none" : history) + "\nNext action?"));
        content.put(new JSONObject().put("type", "image_url").put("image_url",
                new JSONObject().put("url", "data:image/jpeg;base64," + b64)));
        JSONArray messages = new JSONArray()
                .put(new JSONObject().put("role", "system").put("content", sys))
                .put(new JSONObject().put("role", "user").put("content", content));
        JSONObject body = new JSONObject().put("messages", messages).put("max_completion_tokens", 800);

        URL url = new URL(apiEndpoint.replaceAll("/$", "") + "/openai/deployments/" + apiDeployment
                + "/chat/completions?api-version=" + apiVersion);
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setRequestMethod("POST");
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("api-key", apiKey);
        c.setDoOutput(true);
        c.setConnectTimeout(15000); c.setReadTimeout(120000);
        try (OutputStream os = c.getOutputStream()) { os.write(body.toString().getBytes("UTF-8")); }
        int code = c.getResponseCode();
        java.io.InputStream is = code < 400 ? c.getInputStream() : c.getErrorStream();
        StringBuilder sb = new StringBuilder();
        BufferedReader br = new BufferedReader(new java.io.InputStreamReader(is));
        String l; while ((l = br.readLine()) != null) sb.append(l);
        br.close();
        if (code >= 400) throw new RuntimeException("HTTP " + code + ": " + sb.substring(0, Math.min(200, sb.length())));
        String txt = new JSONObject(sb.toString()).getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").getString("content");
        int a = txt.indexOf('{'), z = txt.lastIndexOf('}');
        return new JSONObject(txt.substring(a, z + 1));
    }

    private void injectAction(JSONObject act) {
        String a = act.optString("action");
        try {
            if (a.equals("tap")) tap(act.getInt("x"), act.getInt("y"));
            else if (a.equals("swipe")) swipe(act.getInt("x"), act.getInt("y"), act.getInt("x2"), act.getInt("y2"));
            else if (a.equals("text")) typeText(act.optString("text"));
            else if (a.equals("back")) key(4);
            else if (a.equals("wait")) Thread.sleep(4000);
        } catch (Throwable t) { status("inject failed: " + t); }
    }

    private void tap(float x, float y) {
        InputManager im = getSystemService(InputManager.class);
        long now = SystemClock.uptimeMillis();
        MotionEvent d = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0);
        d.setSource(InputDevice.SOURCE_TOUCHSCREEN); d.setDisplayId(wsDisplayId);
        im.injectInputEvent(d, 0);
        MotionEvent u = MotionEvent.obtain(now, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y, 0);
        u.setSource(InputDevice.SOURCE_TOUCHSCREEN); u.setDisplayId(wsDisplayId);
        im.injectInputEvent(u, 0);
        d.recycle(); u.recycle();
    }

    private void swipe(float x1, float y1, float x2, float y2) {
        InputManager im = getSystemService(InputManager.class);
        long t0 = SystemClock.uptimeMillis();
        MotionEvent d = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, x1, y1, 0);
        d.setSource(InputDevice.SOURCE_TOUCHSCREEN); d.setDisplayId(wsDisplayId); im.injectInputEvent(d, 0); d.recycle();
        for (int i = 1; i <= 8; i++) {
            float fx = x1 + (x2 - x1) * i / 8f, fy = y1 + (y2 - y1) * i / 8f;
            long t = SystemClock.uptimeMillis();
            MotionEvent m = MotionEvent.obtain(t0, t, MotionEvent.ACTION_MOVE, fx, fy, 0);
            m.setSource(InputDevice.SOURCE_TOUCHSCREEN); m.setDisplayId(wsDisplayId); im.injectInputEvent(m, 0); m.recycle();
            try { Thread.sleep(25); } catch (Throwable ig) {}
        }
        long t = SystemClock.uptimeMillis();
        MotionEvent u = MotionEvent.obtain(t0, t, MotionEvent.ACTION_UP, x2, y2, 0);
        u.setSource(InputDevice.SOURCE_TOUCHSCREEN); u.setDisplayId(wsDisplayId); im.injectInputEvent(u, 0); u.recycle();
    }

    private void typeText(String s) {
        // focus is on the workspace field; inject characters via key events through the display
        InputManager im = getSystemService(InputManager.class);
        android.view.KeyCharacterMap kcm = android.view.KeyCharacterMap.load(android.view.KeyCharacterMap.VIRTUAL_KEYBOARD);
        android.view.KeyEvent[] events = kcm.getEvents(s.toCharArray());
        if (events != null) for (android.view.KeyEvent e : events) {
            android.view.KeyEvent ev = new android.view.KeyEvent(e.getDownTime(), e.getEventTime(),
                    e.getAction(), e.getKeyCode(), e.getRepeatCount(), e.getMetaState());
            ev.setDisplayId(wsDisplayId);
            im.injectInputEvent(ev, 0);
        }
    }

    private void key(int code) {
        InputManager im = getSystemService(InputManager.class);
        long now = SystemClock.uptimeMillis();
        android.view.KeyEvent d = new android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_DOWN, code, 0);
        d.setDisplayId(wsDisplayId); im.injectInputEvent(d, 0);
        android.view.KeyEvent u = new android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_UP, code, 0);
        u.setDisplayId(wsDisplayId); im.injectInputEvent(u, 0);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        try { if (vd != null) vd.release(); } catch (Throwable t) {}
        try { if (reader != null) reader.close(); } catch (Throwable t) {}
        try { if (tts != null) tts.shutdown(); } catch (Throwable t) {}
        if (capThread != null) capThread.quitSafely();
        if (agentThread != null) agentThread.quitSafely();
    }
}
