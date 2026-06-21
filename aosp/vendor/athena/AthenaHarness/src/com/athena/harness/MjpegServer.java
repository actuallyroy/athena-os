package com.athena.harness;

import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;

/**
 * Dead-simple MJPEG-over-HTTP server: streams the latest captured frame as
 * multipart/x-mixed-replace so a browser shows a live view of the off-screen
 * virtual display. View via: adb forward tcp:PORT tcp:PORT -> http://localhost:PORT
 */
public class MjpegServer extends Thread {
    private static final String TAG = "Athena";
    private static final String BOUNDARY = "athenaframe";

    private final int mPort;
    private volatile byte[] mLatest = new byte[0];
    private volatile boolean mRunning = true;

    public MjpegServer(int port) {
        super("athena-mjpeg");
        mPort = port;
    }

    public void update(byte[] jpeg) {
        if (jpeg != null && jpeg.length > 0) mLatest = jpeg;
    }

    public void shutdown() {
        mRunning = false;
    }

    @Override
    public void run() {
        try (ServerSocket ss = new ServerSocket()) {
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress("0.0.0.0", mPort));
            Log.i(TAG, "[mjpeg] listening on 0.0.0.0:" + mPort);
            while (mRunning) {
                Socket s = ss.accept();
                Thread t = new Thread(() -> serve(s), "athena-mjpeg-client");
                t.setDaemon(true);
                t.start();
            }
        } catch (Exception e) {
            Log.w(TAG, "[mjpeg] server error: " + e);
        }
    }

    private void serve(Socket s) {
        try (OutputStream out = s.getOutputStream()) {
            // Read the request line to decide: single snapshot vs continuous MJPEG.
            String path = "/";
            try {
                BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream()));
                String line = in.readLine();
                if (line != null) {
                    String[] parts = line.split(" ");
                    if (parts.length >= 2) path = parts[1];
                }
            } catch (Exception ignored) {}

            // /frame -> one JPEG and close (robust for the AI loop).
            if (path.startsWith("/frame") || path.startsWith("/snapshot")) {
                byte[] f = mLatest;
                String h = "HTTP/1.0 200 OK\r\nServer: AthenaHarness\r\nConnection: close\r\n"
                        + "Cache-Control: no-cache\r\nContent-Type: image/jpeg\r\n"
                        + "Content-Length: " + f.length + "\r\n\r\n";
                out.write(h.getBytes());
                if (f.length > 0) out.write(f);
                out.flush();
                return;
            }

            // otherwise -> continuous MJPEG (live browser view).
            String header = "HTTP/1.0 200 OK\r\n"
                    + "Server: AthenaHarness\r\n"
                    + "Connection: close\r\n"
                    + "Cache-Control: no-cache, private\r\n"
                    + "Pragma: no-cache\r\n"
                    + "Content-Type: multipart/x-mixed-replace; boundary=" + BOUNDARY + "\r\n\r\n";
            out.write(header.getBytes());
            while (mRunning && !s.isClosed()) {
                byte[] f = mLatest;
                if (f.length > 0) {
                    String part = "--" + BOUNDARY + "\r\n"
                            + "Content-Type: image/jpeg\r\n"
                            + "Content-Length: " + f.length + "\r\n\r\n";
                    out.write(part.getBytes());
                    out.write(f);
                    out.write("\r\n".getBytes());
                    out.flush();
                }
                Thread.sleep(80); // ~12 fps cap
            }
        } catch (Exception e) {
            // client disconnected — normal
        } finally {
            try { s.close(); } catch (Exception ignored) {}
        }
    }
}
