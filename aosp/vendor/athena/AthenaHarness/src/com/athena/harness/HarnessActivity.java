package com.athena.harness;

import android.app.Activity;
import android.app.ActivityOptions;
import android.app.Presentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.hardware.input.InputManager;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;

/**
 * Athena Primitives Harness — exercises Layer-1 primitives on our platform-signed build:
 *   #1 off-screen TRUSTED virtual display, #4 frame capture, off-screen 3p launch, capability report.
 * Logcat tag: "Athena".
 */
public class HarnessActivity extends Activity {
    static final String TAG = "Athena";
    static final int W = 720, H = 1280, DPI = 320;

    private DisplayManager mDm;
    private ImageReader mReader;
    private VirtualDisplay mVd;
    private Presentation mPresentation;
    private HandlerThread mThread;
    private Handler mHandler;
    private TextView mLog;
    private int mFrameCount = 0;
    private int mTapSaveFrames = 0;   // >0 => save the next frames as post-tap evidence
    private File mOutDir;
    private MjpegServer mServer;
    static final int STREAM_PORT = 8080;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        ScrollView sv = new ScrollView(this);
        mLog = new TextView(this);
        mLog.setPadding(24, 24, 24, 24);
        mLog.setTextSize(11);
        sv.addView(mLog);
        setContentView(sv);

        mOutDir = new File(getFilesDir(), "frames");
        mOutDir.mkdirs();

        mThread = new HandlerThread("athena-capture");
        mThread.start();
        mHandler = new Handler(mThread.getLooper());

        log("=== Athena Primitives Harness ===");
        log("uid=" + android.os.Process.myUid() + " (system=" + android.os.Process.SYSTEM_UID + ")");
        log("outDir=" + mOutDir.getAbsolutePath());

        // Live MJPEG stream of the off-screen display -> http://localhost:STREAM_PORT
        mServer = new MjpegServer(STREAM_PORT);
        mServer.start();
        log("[stream] MJPEG live view on device port " + STREAM_PORT
                + " (adb forward tcp:" + STREAM_PORT + " tcp:" + STREAM_PORT + ")");

        mDm = getSystemService(DisplayManager.class);
        runPrimitives();
    }

    private void runPrimitives() {
        // ---- #4 + #1: create capture target + TRUSTED virtual display ----
        boolean trustedOk = false;
        try {
            mReader = ImageReader.newInstance(W, H, PixelFormat.RGBA_8888, 3);
            mReader.setOnImageAvailableListener(this::onFrame, mHandler);

            int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION;
            // TRUSTED is the path-B flag: lets 3p apps be placed here + receive input.
            try {
                flags |= DisplayManager.VIRTUAL_DISPLAY_FLAG_TRUSTED;
                trustedOk = true;
            } catch (Throwable t) {
                log("TRUSTED flag unavailable: " + t);
            }

            mVd = mDm.createVirtualDisplay("athena-ws0", W, H, DPI, mReader.getSurface(), flags);
            log("[#1 virtual display] CREATED id=" + mVd.getDisplay().getDisplayId()
                    + " trustedFlag=" + trustedOk);
        } catch (Throwable t) {
            log("[#1 virtual display] FAILED: " + t);
            report(trustedOk, false, false);
            return;
        }

        // ---- own-content render to prove capture pipeline (#4) ----
        boolean ownContentOk = false;
        try {
            mPresentation = new Presentation(this, mVd.getDisplay());
            mPresentation.setContentView(makeAnimatedView());
            mPresentation.show();
            ownContentOk = true;
            log("[own-content] Presentation shown on virtual display -> frames should flow");
        } catch (Throwable t) {
            log("[own-content] FAILED: " + t);
        }

        // ---- off-screen 3p launch onto the TRUSTED display ----
        boolean launchOk = false;
        try {
            ActivityOptions opts = ActivityOptions.makeBasic();
            opts.setLaunchDisplayId(mVd.getDisplay().getDisplayId());
            Intent i = new Intent(Intent.ACTION_MAIN);
            i.addCategory(Intent.CATEGORY_LAUNCHER);
            i.setComponent(new ComponentName("com.android.settings",
                    "com.android.settings.Settings"));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
            // Launch a couple seconds after own-content, so we can compare frames.
            mHandler.postDelayed(() -> {
                try {
                    startActivity(i, opts.toBundle());
                    log("[3p launch] Settings launched onto display "
                            + mVd.getDisplay().getDisplayId());
                    // Dismiss our overlay Presentation 1.5s later so the off-screen
                    // Settings activity becomes the visible top window -> capture proves
                    // a real 3p app rendering headlessly on the virtual display.
                    mHandler.postDelayed(() -> {
                        runOnUiThread(() -> {
                            try {
                                if (mPresentation != null) mPresentation.dismiss();
                                log("[3p launch] Presentation dismissed -> capturing Settings");
                            } catch (Throwable t) { log("dismiss failed: " + t); }
                        });
                    }, 1500);
                    // #3 input injection: ~2s after dismiss, tap "Network & internet" (top row)
                    // ON the off-screen display. If the headless Settings navigates, the tap landed.
                    mHandler.postDelayed(() -> injectTap(
                            mVd.getDisplay().getDisplayId(), 360f, 288f), 3500);
                } catch (Throwable t) {
                    log("[3p launch] FAILED: " + t);
                }
            }, 2500);
            launchOk = true;  // dispatch scheduled; actual result logged async
        } catch (Throwable t) {
            log("[3p launch] setup FAILED: " + t);
        }

        report(trustedOk, ownContentOk, launchOk);
    }

    /** ImageReader callback — pull a frame, measure brightness/entropy, save first few as PNG. */
    private void onFrame(ImageReader reader) {
        Image img = null;
        try {
            img = reader.acquireLatestImage();
            if (img == null) return;
            mFrameCount++;

            Image.Plane plane = img.getPlanes()[0];
            ByteBuffer buf = plane.getBuffer();
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            int rowPadding = rowStride - pixelStride * W;

            // Brightness sample (center 100x100) to detect black/secure surfaces.
            long sum = 0; int n = 0;
            for (int y = H / 2 - 50; y < H / 2 + 50; y++) {
                int base = y * rowStride;
                for (int x = W / 2 - 50; x < W / 2 + 50; x++) {
                    int o = base + x * pixelStride;
                    if (o + 2 < buf.limit()) {
                        int r = buf.get(o) & 0xff;
                        int g = buf.get(o + 1) & 0xff;
                        int b = buf.get(o + 2) & 0xff;
                        sum += (r + g + b);
                        n++;
                    }
                }
            }
            int meanLum = n > 0 ? (int) (sum / (3L * n)) : 0;

            // feed the live MJPEG stream
            if (mServer != null) {
                byte[] jpeg = encodeJpeg(buf, pixelStride, rowStride);
                if (jpeg != null) mServer.update(jpeg);
            }

            if (mFrameCount <= 5 || mFrameCount % 30 == 0) {
                boolean black = meanLum < 4;
                log("[#4 frame " + mFrameCount + "] " + W + "x" + H
                        + " meanLum=" + meanLum + (black ? " (BLACK/secure?)" : " (CONTENT)"));
            }
            // Save own-content frames (1-3) AND post-launch frames (40,80) showing the off-screen 3p app.
            if (mFrameCount <= 3 || mFrameCount == 40 || mFrameCount == 80
                    || mFrameCount == 120 || mFrameCount == 160) {
                saveFramePng(buf, pixelStride, rowStride, mFrameCount);
            }
            // After an injected tap, save the next couple frames as "after_tap" evidence.
            if (mTapSaveFrames > 0) {
                saveFramePng(buf, pixelStride, rowStride, 9000 + mTapSaveFrames);
                mTapSaveFrames--;
            }
        } catch (Throwable t) {
            Log.w(TAG, "onFrame error", t);
        } finally {
            if (img != null) img.close();
        }
    }

    private void saveFramePng(ByteBuffer buf, int pixelStride, int rowStride, int idx) {
        try {
            Bitmap bmp = Bitmap.createBitmap(rowStride / pixelStride, H, Bitmap.Config.ARGB_8888);
            buf.rewind();
            bmp.copyPixelsFromBuffer(buf);
            File f = new File(mOutDir, "frame_" + idx + ".png");
            try (FileOutputStream fos = new FileOutputStream(f)) {
                bmp.compress(Bitmap.CompressFormat.PNG, 100, fos);
            }
            log("  saved " + f.getAbsolutePath());
        } catch (Throwable t) {
            Log.w(TAG, "saveFramePng error", t);
        }
    }

    /** #3 — inject a tap targeted at a specific (off-screen) display via InputManager. */
    private void injectTap(int displayId, float x, float y) {
        try {
            InputManager im = getSystemService(InputManager.class);
            long now = SystemClock.uptimeMillis();

            MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0);
            down.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            down.setDisplayId(displayId);
            boolean d = im.injectInputEvent(down, InputManager.INJECT_INPUT_EVENT_MODE_ASYNC);

            MotionEvent up = MotionEvent.obtain(now, SystemClock.uptimeMillis(),
                    MotionEvent.ACTION_UP, x, y, 0);
            up.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            up.setDisplayId(displayId);
            boolean u = im.injectInputEvent(up, InputManager.INJECT_INPUT_EVENT_MODE_ASYNC);

            down.recycle();
            up.recycle();
            log("[#3 input inject] tap(" + (int) x + "," + (int) y + ") -> display " + displayId
                    + " down=" + d + " up=" + u + (d && u ? "  INJECTED ✓" : "  FAILED"));
            // capture the next few frames so we can see if the headless app navigated
            mHandler.postDelayed(() -> { mTapSaveFrames = 3; }, 800);
        } catch (Throwable t) {
            log("[#3 input inject] FAILED: " + t);
        }
    }

    /** Encode the captured frame buffer to JPEG (cropped to WxH) for the live stream. */
    private byte[] encodeJpeg(ByteBuffer buf, int pixelStride, int rowStride) {
        try {
            int padW = rowStride / pixelStride;
            Bitmap full = Bitmap.createBitmap(padW, H, Bitmap.Config.ARGB_8888);
            buf.rewind();
            full.copyPixelsFromBuffer(buf);
            Bitmap crop = (padW > W) ? Bitmap.createBitmap(full, 0, 0, W, H) : full;
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            crop.compress(Bitmap.CompressFormat.JPEG, 70, bos);
            if (crop != full) crop.recycle();
            full.recycle();
            return bos.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    private View makeAnimatedView() {
        LinearLayout ll = new LinearLayout(this);
        ll.setBackgroundColor(Color.rgb(20, 120, 200));
        ll.setGravity(Gravity.CENTER);
        TextView tv = new TextView(this);
        tv.setText("ATHENA WS0\noff-screen render");
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(28);
        tv.setGravity(Gravity.CENTER);
        ll.addView(tv);
        // simple animation so successive frames differ (proves liveness)
        final int[] tick = {0};
        ll.post(new Runnable() {
            @Override public void run() {
                tick[0]++;
                ll.setBackgroundColor(Color.rgb((tick[0] * 7) % 255, 120, 200));
                tv.setText("ATHENA WS0\nframe tick " + tick[0]);
                ll.postDelayed(this, 200);
            }
        });
        return ll;
    }

    private void report(boolean trusted, boolean ownContent, boolean launch) {
        log("");
        log("=== CAPABILITY REPORT ===");
        log("#1 plain VirtualDisplay ......... " + (mVd != null ? "WORKS (from app)" : "FAILED"));
        log("#1b TRUSTED flag ................ " + (trusted ? "GRANTED (path B)" : "needs perm"));
        log("#4 frame capture (ImageReader) .. " + (mReader != null ? "WORKS (from app)" : "FAILED"));
        log("own-content render .............. " + (ownContent ? "WORKS" : "FAILED"));
        log("off-screen 3p launch ............ " + (launch ? "DISPATCHED (see async)" : "FAILED"));
        log("(input injection #3 tested separately via Injector)");
        log("=========================");
    }

    private void log(String s) {
        Log.i(TAG, s);
        runOnUiThread(() -> { if (mLog != null) mLog.append(s + "\n"); });
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        try { if (mServer != null) mServer.shutdown(); } catch (Throwable ignored) {}
        try { if (mPresentation != null) mPresentation.dismiss(); } catch (Throwable ignored) {}
        try { if (mVd != null) mVd.release(); } catch (Throwable ignored) {}
        try { if (mReader != null) mReader.close(); } catch (Throwable ignored) {}
        if (mThread != null) mThread.quitSafely();
    }
}
