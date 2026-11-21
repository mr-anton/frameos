package net.frameos.frameview;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Bundle;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;

/**
 * The panel half of the FrameOS Android frame: the picture the driver
 * publishes in shared memory, and touches back over a Unix socket.
 *
 * Three bitmaps and a rule: a slot is written only when it is neither the one
 * the view draws next nor the one it is drawing now, and a frame counts as
 * delivered only once it reached the screen. A plain View (not a SurfaceView)
 * because the window composites it: a SurfaceView's layer is not captured and
 * not shown over an opaque window on the emulator this was built against.
 */
public class MainActivity extends Activity {
    private static final String TAG = "FrameView";
    // The stand's layout: the runtime's chroot keeps frame.bin and the abstract
    // socket here (docs/android-frame.md). A product build owns the runtime in
    // the app's own storage instead.
    private static final String DIR = "/data/local/tmp/rootfs/ao";
    private static final int HEADER_WORDS = 8;
    private static final int SLOTS = 3;
    private static final String SOCKET_NAME = "frameos-input";

    private final Object lock = new Object();
    private final Bitmap[] slots = new Bitmap[SLOTS];
    private final boolean[] busy = new boolean[SLOTS];
    private int newest = -1;           // a published frame the view has not drawn
    private int lastSlot = -1;         // the last frame that reached the screen
    private volatile boolean drawnTurned;  // the draw turned the picture (a rotation in flight)
    private volatile int turnedDeg = 90;   // which way it was turned
    private boolean running = true;
    private volatile int width = 1280, height = 800;      // the picture (scene canvas)
    private volatile int panelWidth = 1280, panelHeight = 800, rotate = 0;
    private volatile float drawnLeft, drawnTop, drawnW, drawnH;

    private Frame view;
    private volatile OutputStream out;
    private LocalServerSocket server;
    private boolean served;
    private boolean drawnOnce;
    private Runnable adaptRunnable;
    volatile long drawStartMs;
    private volatile int requestedW, requestedH;
    private volatile long restartMs;
    private static final String ADMIN_USER = "admin";
    private static final String ADMIN_PASS = "frameos";

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        view = new Frame(this);
        setContentView(view);
        view.setSystemUiVisibility(immersiveFlags());
        ensureInput();
        new Thread(this::readLoop, "frame-read").start();
    }

    // ------------------------------------------------------------- the file

    private void readLoop() {
        MappedByteBuffer map = null;
        int headerBytes = HEADER_WORDS * 4;
        int seen = -1;
        long lastReport = System.currentTimeMillis();
        int frames = 0;
        while (running) {
            try {
                if (map == null) {
                    map = mapFrame(headerBytes);
                    if (map == null) { sleep(300); continue; }
                }
                int slotSeq = map.getInt(16);
                if (slotSeq == seen) { sleep(3); continue; }
                int w = map.getInt(4), h = map.getInt(8);
                int rot = map.getInt(24), panel = map.getInt(28);
                if (w > 0 && h > 0 && (w != width || h != height)) {
                    if (restartMs > 0) {
                        Log.i(TAG, "picture " + w + "x" + h + " after " + (System.currentTimeMillis() - restartMs) + " ms");
                        restartMs = 0;
                    }
                    synchronized (lock) {
                        width = w; height = h;
                        for (int i = 0; i < SLOTS; i++) {
                            slots[i] = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565);
                        }
                    }
                }
                rotate = rot;
                if (panel != 0) {
                    panelWidth = panel >>> 16;
                    panelHeight = panel & 0xffff;
                }
                int slot = slotSeq & 1;
                long slotBytes = (long) width * height * 2;
                ByteBuffer slice = map.duplicate().order(ByteOrder.LITTLE_ENDIAN);
                int start = (int) (headerBytes + slot * slotBytes);
                slice.position(start);
                slice.limit((int) (start + slotBytes));
                int target = -1;
                synchronized (lock) {
                    for (int i = 0; i < SLOTS; i++) {
                        if (!busy[i] && slots[i] != null && i != newest) { target = i; break; }
                    }
                    if (target < 0) { sleep(2); continue; }
                    busy[target] = true;
                }
                slots[target].copyPixelsFromBuffer(slice);
                synchronized (lock) {
                    newest = target;
                    busy[target] = false;
                }
                seen = slotSeq;
                view.postInvalidateOnAnimation();
                frames++;
            } catch (Exception e) {
                Log.w(TAG, "read failed: " + e);
                map = null;
                sleep(300);
            }
            long now = System.currentTimeMillis();
            if (now - lastReport >= 1000) {
                Log.i(TAG, "fps=" + frames + " touch=" + (out != null));
                frames = 0;
                lastReport = now;
            }
        }
    }

    private MappedByteBuffer mapFrame(int headerBytes) {
        try {
            File file = new File(DIR, "frame.bin");
            if (!file.exists() || file.length() < headerBytes) return null;
            RandomAccessFile raf = new RandomAccessFile(file, "r");
            MappedByteBuffer map = raf.getChannel()
                    .map(FileChannel.MapMode.READ_ONLY, 0, file.length());
            map.order(ByteOrder.LITTLE_ENDIAN);
            if (map.getInt(0) != 0x464D5241) return null;
            width = map.getInt(4);
            height = map.getInt(8);
            Log.i(TAG, "frame.bin " + width + "x" + height);
            synchronized (lock) {
                for (int i = 0; i < SLOTS; i++) {
                    if (slots[i] == null || slots[i].getWidth() != width
                            || slots[i].getHeight() != height) {
                        slots[i] = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565);
                    }
                }
            }
            return map;
        } catch (Exception e) {
            Log.w(TAG, "map failed: " + e);
            return null;
        }
    }

    // ------------------------------------------------------------- the view

    /**
     * The frame to draw: a published one, else the last one that reached the
     * screen. The second half matters on a resize (a rotation): the view is
     * re-measured and asks for a redraw while the scene, unchanged, publishes
     * nothing new.
     */
    synchronized int takeFrameSlot() {
        int slot = newest >= 0 ? newest : lastSlot;
        if (slot >= 0) busy[slot] = true;
        return slot;
    }

    Bitmap frameBitmap(int slot) { return slots[slot]; }

    void doneWithSlot(int slot) {
        synchronized (lock) {
            busy[slot] = false;
            if (newest == slot) newest = -1;
        }
    }

    /** Draws the newest frame; a frame leaves `newest` only once it is drawn. */
    static final class Frame extends View {
        private final MainActivity host;
        private final Paint paint = new Paint();

        Frame(MainActivity host) {
            super(host);
            this.host = host;
            setBackgroundColor(Color.BLACK);
            paint.setFilterBitmap(false);
        }

        @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            Log.i(TAG, "size " + oldw + "x" + oldh + " -> " + w + "x" + h);
            host.drawStartMs = System.currentTimeMillis();
            host.scheduleAdapt(w, h);
            // A rotation or a display resize: the surface is cleared, and the
            // scene may have nothing new to publish, so repaint the last frame.
            postInvalidateOnAnimation();
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            host.onTouch(event);
            return true;
        }

        @Override protected void onDraw(Canvas canvas) {
            int slot = host.takeFrameSlot();
            if (slot < 0) return;
            int w = host.width, h = host.height;
            Bitmap frame = host.frameBitmap(slot);
            canvas.drawColor(Color.BLACK);
            if (frame != null) {
                int cw = canvas.getWidth(), ch = canvas.getHeight();
                if (cw == w && ch == h) {
                    // 1:1, no filter: the picture and the screen are the same size.
                    canvas.drawBitmap(frame, 0, 0, paint);
                    host.drawnLeft = 0; host.drawnTop = 0;
                    host.drawnW = w; host.drawnH = h;
                    host.drawnTurned = false;
                } else if (cw == h && ch == w) {
                    // A rotation is in flight: the display changed before the
                    // runtime re-rendered this scene. Draw the picture TURNED —
                    // pixel exact, no scaling — so the frame never shows a
                    // letterboxed picture in the old orientation while it waits.
                    int deg = host.displayRotation() == 270 ? 270 : 90;
                    host.turnedDeg = deg;
                    canvas.save();
                    canvas.rotate(deg, cw / 2f, ch / 2f);
                    int left = cw / 2 - w / 2, top = ch / 2 - h / 2;
                    canvas.drawBitmap(frame, null,
                            new Rect(left, top, left + w, top + h), paint);
                    canvas.restore();
                    host.drawnTurned = true;
                } else {
                    float scale = Math.min(canvas.getWidth() / (float) w,
                            canvas.getHeight() / (float) h);
                    int dw = Math.round(w * scale), dh = Math.round(h * scale);
                    int left = (canvas.getWidth() - dw) / 2;
                    int top = (canvas.getHeight() - dh) / 2;
                    Paint scaled = new Paint();
                    scaled.setFilterBitmap(true);
                    canvas.drawBitmap(frame, null, new Rect(left, top, left + dw, top + dh), scaled);
                    host.drawnTurned = false;
                }
            }
            host.lastSlot = slot;
            host.doneWithSlot(slot);
            if (host.drawStartMs > 0) {
                Log.i(TAG, "paint after resize: " + (System.currentTimeMillis() - host.drawStartMs) + " ms");
                host.drawStartMs = 0;
            }
            if (!host.drawnOnce) {
                host.drawnOnce = true;
                Log.i(TAG, "first frame drawn");
            }
        }
    }

    // ------------------------------------------------------------ the touch

    private synchronized void ensureInput() {
        if (served) return;
        served = true;
        new Thread(this::serveInput, "frame-input").start();
    }

    /**
     * The app owns the socket: it lives in this app's storage with this app's
     * SELinux label, and the runtime dials it. A socket the runtime created
     * would be a `shell_data_file` this app may not connect to.
     */
    private void serveInput() {
        // An abstract socket: no filesystem path, and so no SELinux file label
        // the runtime would have to be allowed to connect to. A quick restart
        // can find the name still taken by the previous instance, so binding is
        // retried rather than given up on.
        while (running && server == null) {
            try {
                server = new LocalServerSocket(SOCKET_NAME);
                Log.i(TAG, "input listening on @" + SOCKET_NAME);
            } catch (Exception e) {
                Log.w(TAG, "input listen failed: " + e + ", retrying");
                sleep(500);
            }
        }
        if (server == null) return;
        while (running) {
            try {
                LocalSocket client = server.accept();
                out = client.getOutputStream();
                Log.i(TAG, "driver connected");
                while (out != null && running) sleep(200);
                try { client.close(); } catch (Exception ignored) { }
            } catch (Exception e) {
                Log.w(TAG, "accept failed: " + e);
                sleep(500);
            }
        }
    }

    /**
     * The picture is handed over in PANEL space — the runtime has already
     * turned the scene for a `rotate` setting — so a finger on the screen is
     * already a panel point; only the letterbox is undone here. `rotate` and
     * the panel size in the header are informational (the service window's
     * rotation is the panel's, not this app's).
     */
    void sendTouch(char kind, float x, float y) {
        OutputStream stream = out;
        if (stream == null) { ensureInput(); return; }
        int w = width, h = height;
        int cw = view.getWidth(), ch = view.getHeight();
        float fx, fy;
        if (drawnTurned) {
            // The picture is on screen turned by this app while the runtime
            // re-renders it (see onDraw): the inverse of that turn about the
            // centre, so the finger becomes a picture pixel again.
            if (turnedDeg == 270) {
                fx = w / 2f - (y - ch / 2f);
                fy = h / 2f + (x - cw / 2f);
            } else {
                fx = (y - ch / 2f) + w / 2f;
                fy = (cw / 2f - x) + h / 2f;
            }
        } else {
            float left = drawnLeft, top = drawnTop, dw = drawnW, dh = drawnH;
            if (dw <= 0 || dh <= 0) return;
            fx = (x - left) / dw * w;
            fy = (y - top) / dh * h;
        }
        if (fx < 0 || fy < 0 || fx >= w || fy >= h) return; // outside the picture
        int px = (int) fx, py = (int) fy;
        try {
            stream.write((kind + " " + px + " " + py + "\n").getBytes());
            stream.flush();
        } catch (Exception e) {
            Log.w(TAG, "touch failed: " + e);
            out = null;
        }
    }

    void onTouch(MotionEvent event) {
        float x = event.getX(), y = event.getY();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: sendTouch('d', x, y); break;
            case MotionEvent.ACTION_MOVE: sendTouch('m', x, y); break;
            case MotionEvent.ACTION_UP: sendTouch('u', x, y); break;
            case MotionEvent.ACTION_CANCEL: sendTouch('c', x, y); break;
            default: break;
        }
    }

    /** The frame is the home screen: Back does nothing, it does not close it. */
    @Override public void onBackPressed() { }

    /** Any system interaction shows the bars; put the frame back to full screen. */
    /**
     * A frame is mounted once, so the panel must BE the screen: on a display
     * size change this rewrites width/height in frame.json and asks the
     * runtime to start again, rather than fitting the old picture with bars.
     */
    /**
     * The view's size IS the panel: it is what the picture is drawn into, so
     * the two always match and nothing is letterboxed. (The display's own size
     * is not usable here: during a rotation it still reports the old
     * orientation, which made the app rewrite the panel to the size it was
     * leaving.)
     */
    void scheduleAdapt(int w, int h) {
        final int pw = w, ph = h;
        if (adaptRunnable != null) view.removeCallbacks(adaptRunnable);
        adaptRunnable = () -> adaptPanelToScreen(pw, ph);
        // Let the rotation settle: size events arrive more than once. Short on
        // purpose — this is a person waiting, and a reload costs ~20 ms.
        view.postDelayed(adaptRunnable, 150);
    }

    private void adaptPanelToScreen(int w, int h) {
        if (w <= 0 || h <= 0) return;
        // The picture is what the viewer sees, so its size is the truth: the
        // driver's panel word is written once at its start and would go stale
        // after a reload.
        if (w == width && h == height) return;            // already right
        if (w == requestedW && h == requestedH) return;   // already asked for it
        Log.i(TAG, "picture " + width + "x" + height + " -> screen " + w + "x" + h);
        if (!rewritePanel(w, h)) return;
        requestedW = w;
        requestedH = h;
        reloadRuntime(w, h);
    }

    private File frameConfig() {
        // Prototype layout: the runtime's config sits beside the frame dir.
        File root = new File(DIR).getParentFile();
        return new File(new File(root, "boot"), "frame.json");
    }

    private boolean rewritePanel(int w, int h) {
        File file = frameConfig();
        try {
            byte[] bytes = new byte[(int) file.length()];
            try (FileInputStream in = new FileInputStream(file)) {
                int read = 0;
                while (read < bytes.length) {
                    int got = in.read(bytes, read, bytes.length - read);
                    if (got <= 0) break;
                    read += got;
                }
            }
            String text = new String(bytes, "UTF-8")
                    .replaceAll("\"width\"\\s*:\\s*\\d+", "\"width\": " + w)
                    .replaceAll("\"height\"\\s*:\\s*\\d+", "\"height\": " + h);
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(text.getBytes("UTF-8"));
            }
            Log.i(TAG, "frame.json: panel " + w + "x" + h);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "frame.json write failed: " + e);
            return false;
        }
    }

    private volatile String sessionCookie;

    /**
     * A reload, not a restart: the runtime re-reads frame.json and draws the
     * scene again at the new size, so there is no process to bring back and no
     * downtime. The admin session is kept across rotations — the frame rate
     * limits its login route, so a login per rotation ends in 429.
     */
    private void reloadRuntime(int w, int h) {
        new Thread(() -> {
            try {
                String cookie = sessionCookie;
                if (cookie == null) {
                    cookie = adminLogin();
                    if (cookie == null) {
                        Log.w(TAG, "no admin session, panel left as it is");
                        return;
                    }
                    sessionCookie = cookie;
                }
                restartMs = System.currentTimeMillis();
                int code = post("http://127.0.0.1:8787/event/reload", "{}", cookie);
                if (code == 401) sessionCookie = null;
                Log.i(TAG, "reload for " + w + "x" + h + ": http " + code);
            } catch (Exception e) {
                Log.w(TAG, "reload failed: " + e);
            }
        }, "frame-adapt").start();
    }

    /** The frame's own admin login; null when it refused (401, 429). */
    private String adminLogin() {
        try {
            java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                    new java.net.URL("http://127.0.0.1:8787/api/admin/login").openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(3000);
            c.setReadTimeout(5000);
            c.setRequestProperty("Content-Type", "application/json");
            c.getOutputStream().write(("{\"username\":\"" + ADMIN_USER + "\",\"password\":\"" + ADMIN_PASS + "\"}")
                    .getBytes("UTF-8"));
            int code = c.getResponseCode();
            String setCookie = c.getHeaderField("Set-Cookie");
            if (code == 200 && setCookie != null) {
                Log.i(TAG, "admin session ok");
                return setCookie.split(";", 2)[0];
            }
            Log.w(TAG, "admin login refused: http " + code);
            return null;
        } catch (Exception e) {
            Log.w(TAG, "admin login failed: " + e);
            return null;
        }
    }

    private int post(String url, String body, String cookie) throws Exception {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(3000);
        c.setReadTimeout(5000);
        c.setRequestProperty("Content-Type", "application/json");
        if (cookie != null) c.setRequestProperty("Cookie", cookie);
        c.getOutputStream().write(body.getBytes("UTF-8"));
        return c.getResponseCode();
    }

    /** The display's rotation in degrees (0, 90, 180, 270). */
    int displayRotation() {
        int r = getWindowManager().getDefaultDisplay().getRotation();
        return r == 1 ? 90 : r == 3 ? 270 : r == 2 ? 180 : 0;
    }

    private static int immersiveFlags() {
        return View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                // The content is laid out under the bars too, so a moment with
                // them showing never shrinks the area the picture covers.
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }

    @Override protected void onDestroy() {
        running = false;
        try { if (out != null) out.close(); } catch (Exception ignored) { }
        try { if (server != null) server.close(); } catch (Exception ignored) { }
        super.onDestroy();
    }
}
