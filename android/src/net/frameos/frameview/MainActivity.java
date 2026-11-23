package net.frameos.frameview;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Log;
import android.view.MotionEvent;
import android.view.OrientationEventListener;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;

/**
 * The panel half of the FrameOS Android frame: the picture the driver
 * publishes in shared memory, and touches back over a Unix socket.
 *
 * The window is locked to the display's natural orientation and never
 * resizes. The device's physical angle comes from the accelerometer and is
 * sent to the runtime as frame.json's `rotate`; the scene is drawn at the
 * rotated size and the picture is turned by this app's canvas (the GPU), so
 * the panel stays 1280x800 and a finger is always a panel pixel.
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
    private final int[] slotRotate = new int[SLOTS];   // the turn of that picture
    private int newest = -1;           // a published frame the view has not drawn
    private volatile int lastSlot = -1; // the last frame that reached the screen
    private boolean running = true;
    private volatile int width = 1280, height = 800;      // the picture (scene canvas)
    private volatile int rotate = 0;                      // the picture's turn
    private volatile int requestedRotate = -1;            // the last rotate asked for
    private volatile int deviceRotate = -1;               // the settled physical angle
    private volatile long lastRotateMs;                   // when the last save landed

    private Frame view;
    private volatile OutputStream out;
    private LocalServerSocket server;
    private boolean served;
    private boolean drawnOnce;
    private volatile long reloadStartedMs;
    private volatile long lastNoFrameMs;
    private OrientationEventListener orientation;
    private Runnable rotateRunnable;
    private volatile int pendingRotate = -1;
    private volatile String sessionCookie;
    private final Object rotateLock = new Object();
    private volatile int retrySeconds = 3;
    private static final String ADMIN_USER = "admin";
    private static final String ADMIN_PASS = "frameos";

    // The panel's own settings (Panel.java). `rotate` is the one value that
    // must also reach the runtime: the scene is rendered at the turned size.
    private static final int AUTO = -1;
    private static final int UNSET = -2;
    private static final int ADMIN_FINGERS = 4;
    private SharedPreferences prefs;
    private int storedRotate = AUTO;
    private Panel panel;
    private volatile int lastFps;
    private volatile long lastFrameMs;

    // The four-finger tap: the peak finger count of the gesture running now,
    // and whether it already belongs to the panel (its touches are eaten).
    private boolean claimed;
    private boolean tapValid;
    private long tapStartedMs;
    private int tapPeak;
    private float tapDownX, tapDownY;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("frameview", MODE_PRIVATE);
        storedRotate = prefs.getInt("rotate", UNSET);
        boolean firstRun = storedRotate == UNSET;
        if (firstRun) {
            // First start: the panel comes up once, so how the frame hangs is
            // chosen before a picture is on it. It is the panel's other job.
            storedRotate = AUTO;
            prefs.edit().putInt("rotate", AUTO).apply();
        }
        view = new Frame(this);
        panel = new Panel(this);
        panel.setVisibility(View.GONE);
        FrameLayout root = new FrameLayout(this) {
            @Override public boolean dispatchTouchEvent(MotionEvent event) {
                return adminGesture(event) || super.dispatchTouchEvent(event);
            }
        };
        FrameLayout.LayoutParams fill = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        root.addView(view, fill);
        root.addView(panel, new FrameLayout.LayoutParams(fill));
        setContentView(root);
        root.setSystemUiVisibility(immersiveFlags());
        applyBrightness(prefs.getFloat("brightness", 0.8f));
        applyKeepOn(prefs.getBoolean("keepOn", true));
        ensureInput();
        new Thread(this::readLoop, "frame-read").start();
        orientation = new OrientationEventListener(this) {
            @Override public void onOrientationChanged(int degrees) {
                if (degrees == ORIENTATION_UNKNOWN) return;
                scheduleRotate(snap(degrees));
            }
        };
        if (!orientation.canDetectOrientation()) {
            Log.w(TAG, "no orientation sensor: the frame stays at rotate " + storedRotate);
        }
        if (storedRotate >= 0) {
            // A fixed angle is the truth from the first moment: no sensor, and
            // no wait for one to settle. The save retries until the runtime is up.
            deviceRotate = storedRotate;
            requestRotate(storedRotate);
        }
        if (firstRun) showPanel();
    }

    @Override protected void onResume() {
        super.onResume();
        if (orientation != null && storedRotate < 0 && orientation.canDetectOrientation()) {
            orientation.enable();
        }
    }

    @Override protected void onPause() {
        if (orientation != null) orientation.disable();
        super.onPause();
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
                int rot = map.getInt(24);
                if (w > 0 && h > 0 && (w != width || h != height)) {
                    // Wait for the view to let go of the old picture before
                    // replacing the bitmaps: one it is about to draw would
                    // flash empty. `busy` is cleared under the same lock.
                    boolean busySlot;
                    synchronized (lock) {
                        busySlot = false;
                        for (int i = 0; i < SLOTS; i++) if (busy[i]) busySlot = true;
                        if (!busySlot) {
                            width = w; height = h;
                            newest = -1;
                            lastSlot = -1;
                            for (int i = 0; i < SLOTS; i++) {
                                slots[i] = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565);
                            }
                        }
                    }
                    if (busySlot) { sleep(2); continue; }
                    if (reloadStartedMs > 0) {
                        Log.i(TAG, "picture " + w + "x" + h + " after " + (System.currentTimeMillis() - reloadStartedMs) + " ms");
                        reloadStartedMs = 0;
                    }
                }
                rotate = rot;
                int slot = slotSeq & 1;
                long slotBytes = (long) width * height * 2;
                ByteBuffer slice = map.duplicate().order(ByteOrder.LITTLE_ENDIAN);
                int start = (int) (headerBytes + slot * slotBytes);
                slice.position(start);
                slice.limit((int) (start + slotBytes));
                int target = -1;
                synchronized (lock) {
                    for (int i = 0; i < SLOTS; i++) {
                        // Never a slot the view may repaint while this copies:
                        // the newest pending one, and the last one it drew.
                        if (!busy[i] && slots[i] != null && i != newest && i != lastSlot) {
                            target = i;
                            break;
                        }
                    }
                    if (target < 0) { sleep(2); continue; }
                    busy[target] = true;
                }
                slots[target].copyPixelsFromBuffer(slice);
                if (System.currentTimeMillis() - lastRotateMs < 3000) logIfUniform(slots[target], w, h, rot);
                synchronized (lock) {
                    newest = target;
                    busy[target] = false;
                    slotRotate[target] = rot;
                }
                seen = slotSeq;
                lastFrameMs = System.currentTimeMillis();
                view.postInvalidateOnAnimation();
                frames++;
            } catch (Exception e) {
                Log.w(TAG, "read failed: " + e);
                map = null;
                sleep(300);
            }
            long now = System.currentTimeMillis();
            if (now - lastReport >= 1000) {
                Log.i(TAG, "fps=" + frames + " touch=" + (out != null)
                        + " rotate=" + rotate + " device=" + deviceRotate);
                lastFps = frames;
                frames = 0;
                lastReport = now;
            }
        }
    }

    /**
     * A frame that is one flat colour after a turn is the grey flash some
     * rotations show; say which it was so the next one can be told apart from
     * an emulator glitch.
     */
    private void logIfUniform(Bitmap frame, int w, int h, int rot) {
        int sx = Math.max(1, w / 12), sy = Math.max(1, h / 12);
        int min = 255, max = 0;
        long sum = 0;
        int n = 0;
        for (int y = 0; y < h; y += sy) {
            for (int x = 0; x < w; x += sx) {
                int p = frame.getPixel(x, y);
                int lum = (((p >> 16) & 255) * 77 + ((p >> 8) & 255) * 150 + (p & 255) * 29) >> 8;
                sum += lum;
                n++;
                if (lum < min) min = lum;
                if (lum > max) max = lum;
            }
        }
        if (max - min < 16) {
            Log.i(TAG, "uniform frame lum=" + (sum / n) + " " + w + "x" + h + " rot=" + rot);
        }
    }

    private MappedByteBuffer mapFrame(int headerBytes) {        try {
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
            // The runtime is up (it wrote the file): a fixed angle the first
            // save could not deliver yet is sent now, not left to the backoff.
            if (storedRotate >= 0 && requestedRotate != storedRotate) requestRotate(storedRotate);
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

    /** The frame to draw: a published one, else the last one that reached the screen. */
    int takeFrameSlot() {
        synchronized (lock) {
            int slot = newest >= 0 ? newest : lastSlot;
            if (slot >= 0) busy[slot] = true;
            return slot;
        }
    }

    Bitmap frameBitmap(int slot) { return slots[slot]; }

    /** The turn that belongs to the picture in `slot`, not the newest header. */
    int frameRotate(int slot) { return slotRotate[slot]; }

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
            // The activity is locked to the panel's natural orientation, so
            // this is only a system-bar edge; repaint what is there.
            postInvalidateOnAnimation();
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            host.onTouch(event);
            return true;
        }

        @Override protected void onDraw(Canvas canvas) {
            int slot = host.takeFrameSlot();
            if (slot < 0) {
                long now = System.currentTimeMillis();
                if (now - host.lastNoFrameMs > 1000) {
                    host.lastNoFrameMs = now;
                    Log.i(TAG, "draw with no frame");
                }
                return;
            }
            Bitmap frame = host.frameBitmap(slot);
            if (frame == null) {
                host.doneWithSlot(slot);
                return;
            }
            int w = frame.getWidth(), h = frame.getHeight();
            canvas.drawColor(Color.BLACK);
            int cw = canvas.getWidth(), ch = canvas.getHeight();
            int deg = host.frameRotate(slot) % 360;
            // The picture is the scene as it was drawn; the app turns it into
            // the panel. 90 and 270 swap the drawn dimensions, so after the
            // turn it covers the window exactly. Scale only if the window is
            // somehow not the panel (a system bar).
            int iw = (deg == 90 || deg == 270) ? h : w;
            int ih = (deg == 90 || deg == 270) ? w : h;
            float scale = Math.min(1f, Math.min(cw / (float) iw, ch / (float) ih));
            float dw = w * scale, dh = h * scale;
            float left = (cw - dw) / 2f, top = (ch - dh) / 2f;
            canvas.save();
            canvas.rotate(deg, cw / 2f, ch / 2f);
            canvas.drawBitmap(frame, null,
                    new Rect(Math.round(left), Math.round(top),
                            Math.round(left + dw), Math.round(top + dh)), paint);
            canvas.restore();
            host.lastSlot = slot;
            host.doneWithSlot(slot);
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
     * The window is the panel: it is locked to the natural orientation and
     * never resized, so the finger is already a panel pixel. The runtime turns
     * it into a scene point with the frame's `rotate`.
     */
    void sendTouch(char kind, float x, float y) {
        OutputStream stream = out;
        if (stream == null) { ensureInput(); return; }
        int w = view.getWidth(), h = view.getHeight();
        if (x < 0 || y < 0 || x >= w || y >= h) return; // outside the picture
        try {
            stream.write((kind + " " + (int) x + " " + (int) y + "\n").getBytes());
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

    /**
     * Four fingers, still, all up within 1.5 s: the panel. Read before any
     * child sees the event, so the same rule opens and closes it and the
     * picture never gets a gesture meant for the panel. Once the fourth
     * finger lands the gesture is eaten whole (the scene gets `c`, a cancel),
     * and the panel comes up on the release, so a resting palm does nothing.
     *
     * @return true while this gesture belongs to the panel.
     */
    private boolean adminGesture(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            claimed = false;
            tapValid = true;
            tapPeak = event.getPointerCount();
            tapStartedMs = event.getEventTime();
            tapDownX = event.getX();
            tapDownY = event.getY();
            return false;
        }
        if (action == MotionEvent.ACTION_POINTER_DOWN) {
            tapPeak = Math.max(tapPeak, event.getPointerCount());
            if (tapPeak >= ADMIN_FINGERS && !claimed) {
                claimed = true;
                sendTouch('c', event.getX(), event.getY());
            }
            return claimed;
        }
        if (action == MotionEvent.ACTION_MOVE) {
            float slop = 40 * getResources().getDisplayMetrics().density;
            float dx = event.getX() - tapDownX, dy = event.getY() - tapDownY;
            if (dx * dx + dy * dy > slop * slop) tapValid = false;
            return claimed;
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            boolean wasClaimed = claimed;
            claimed = false;
            if (wasClaimed && tapValid && action == MotionEvent.ACTION_UP
                    && event.getEventTime() - tapStartedMs <= 1500) {
                togglePanel();
            }
            return wasClaimed;
        }
        return claimed;
    }

    // ------------------------------------------------------------- the panel

    void togglePanel() {
        if (panel.getVisibility() == View.VISIBLE) hidePanel(); else showPanel();
    }

    void showPanel() {
        panel.refresh();
        panel.setVisibility(View.VISIBLE);
    }

    void hidePanel() {
        panel.setVisibility(View.GONE);
    }

    int storedRotation() { return storedRotate; }

    float brightness() { return prefs.getFloat("brightness", 0.8f); }

    boolean keepOn() { return prefs.getBoolean("keepOn", true); }

    void setOrientation(int deg) {
        storedRotate = deg;
        prefs.edit().putInt("rotate", deg).apply();
        if (deg >= 0) {
            if (orientation != null) orientation.disable();
            deviceRotate = deg;
            requestRotate(deg);
        } else if (orientation != null && orientation.canDetectOrientation()) {
            orientation.enable();
        }
        panel.refresh();
    }

    void setBrightness(float value) {
        float level = Math.max(0.05f, Math.min(1f, value));
        prefs.edit().putFloat("brightness", level).apply();
        applyBrightness(level);
    }

    void setKeepOn(boolean on) {
        prefs.edit().putBoolean("keepOn", on).apply();
        applyKeepOn(on);
        panel.refresh();
    }

    private void applyBrightness(float value) {
        WindowManager.LayoutParams attributes = getWindow().getAttributes();
        attributes.screenBrightness = value;
        getWindow().setAttributes(attributes);
    }

    private void applyKeepOn(boolean on) {
        if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    String diagnostics() {
        long age = lastFrameMs == 0 ? -1 : System.currentTimeMillis() - lastFrameMs;
        String fresh = age < 0 ? "no frame yet"
                : "frame " + (age < 2000 ? age + " ms" : (age / 1000) + " s") + " ago";
        return "scene " + width + "x" + height + ", rotate " + rotate + "\n"
                + lastFps + " fps, input " + (out != null ? "connected" : "not connected") + "\n"
                + fresh;
    }

    void redraw() {
        runtimeAction("/reload", "Redraw");
    }

    void restartRuntime() {
        runtimeAction("/restart", "Restart FrameOS");
    }

    /** A frame API verb, answered with a toast: the panel stays usable either way. */
    private void runtimeAction(String path, String what) {
        new Thread(() -> {
            String note;
            try {
                int code = postFrame(path, "{}");
                note = code == 200 ? what + ": ok" : what + " refused: http " + code;
            } catch (Exception e) {
                note = what + " failed: " + e;
            }
            final String message = note;
            runOnUiThread(() -> Toast.makeText(this, message, Toast.LENGTH_SHORT).show());
        }, "frame-action").start();
    }

    void openAndroidSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_SETTINGS));
        } catch (Exception e) {
            Log.w(TAG, "android settings: " + e);
        }
    }

    /** The frame is the home screen: this is the way out of it. */
    void leaveFrame() {
        try {
            startActivity(new Intent(Settings.ACTION_HOME_SETTINGS));
        } catch (Exception e) {
            Log.w(TAG, "home settings: " + e);
        }
    }

    /** The frame is the home screen: Back hides the panel and does nothing else. */
    @Override public void onBackPressed() {
        if (panel != null && panel.getVisibility() == View.VISIBLE) hidePanel();
    }

    // --------------------------------------------------------- the rotation

    private static int snap(int degrees) {
        // OrientationEventListener measures the device's turn counter-clockwise;
        // frame.json's `rotate` and Canvas.rotate turn the picture clockwise.
        int r = Math.round(degrees / 90f) * 90;
        return (360 - r) % 360;
    }

    /**
     * A physical angle, once the accelerometer has settled. The window does
     * not rotate: the runtime re-renders the scene at the turned size and the
     * canvas turns the picture, so there is no display animation and no
     * resize.
     */
    private void scheduleRotate(int deg) {
        if (deg == pendingRotate) return;
        pendingRotate = deg;
        if (rotateRunnable != null) view.removeCallbacks(rotateRunnable);
        rotateRunnable = () -> applyRotate(deg);
        view.postDelayed(rotateRunnable, 200);
    }

    private void applyRotate(int deg) {
        if (deg == deviceRotate) return;
        deviceRotate = deg;
        Log.i(TAG, "device rotated " + deg);
        requestRotate(deg);
    }

    /**
     * Sent as frame.json's `rotate` through the runtime's own frame API: the
     * runtime writes the config atomically (as root; the app may not create a
     * file in the boot directory under SELinux) and reloads itself. `width`
     * and `height` stay the panel's, so the driver's panel hint stays true.
     */
    private void requestRotate(int deg) {
        new Thread(() -> {
            boolean ok;
            synchronized (rotateLock) {
                if (deg != deviceRotate) return; // a newer angle is in flight
                requestedRotate = deg;
                ok = saveRotate(deg);
            }
            if (ok) {
                retrySeconds = 3;
                return;
            }
            if (requestedRotate == deg) requestedRotate = -1;
            if (deg == deviceRotate) {
                // The runtime may still be starting (the app is the launcher
                // and comes up first); keep the physical angle as the truth.
                int delay = retrySeconds;
                retrySeconds = Math.min(retrySeconds * 2, 60);
                view.postDelayed(() -> { if (deg == deviceRotate) requestRotate(deg); }, delay * 1000L);
            }
        }, "frame-rotate").start();
    }

    private boolean saveRotate(int deg) {
        reloadStartedMs = System.currentTimeMillis();
        try {
            int code = postFrame("", "{\"rotate\":" + deg + "}");
            if (code == 200) {
                lastRotateMs = System.currentTimeMillis();
                Log.i(TAG, "rotate " + deg + ": http 200");
                return true;
            }
            reloadStartedMs = 0;
            Log.w(TAG, "rotate " + deg + " refused: http " + code);
            return false;
        } catch (Exception e) {
            reloadStartedMs = 0;
            Log.w(TAG, "rotate failed: " + e);
            return false;
        }
    }

    /**
     * A POST to the runtime's frame API for the frame it reports. 0 when the
     * admin login itself failed, which is what a runtime still starting looks
     * like: the caller has its own retry.
     */
    private int postFrame(String suffix, String body) throws Exception {
        String cookie = sessionCookie;
        if (cookie == null) {
            cookie = adminLogin();
            if (cookie == null) return 0;
            sessionCookie = cookie;
        }
        String id = frameId(cookie);
        if (id == null) return 0;
        int code = post("http://127.0.0.1:8787/api/frames/"
                + URLEncoder.encode(id, "UTF-8").replace("+", "%20") + suffix, body, cookie);
        if (code == 401) sessionCookie = null;
        return code;
    }

    /** The runtime's one frame; its id names the save route. */
    private String frameId(String cookie) throws Exception {
        JSONArray frames = new JSONObject(get("http://127.0.0.1:8787/api/frames", cookie))
                .getJSONArray("frames");
        return frames.length() == 0 ? null : String.valueOf(frames.getJSONObject(0).get("id"));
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

    private String get(String url, String cookie) throws Exception {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        c.setRequestMethod("GET");
        c.setConnectTimeout(3000);
        c.setReadTimeout(5000);
        if (cookie != null) c.setRequestProperty("Cookie", cookie);
        int code = c.getResponseCode();
        if (code == 401) sessionCookie = null;
        if (code != 200) throw new Exception("http " + code);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) body.write(buffer, 0, read);
            return body.toString("UTF-8");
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
        if (orientation != null) orientation.disable();
        try { if (out != null) out.close(); } catch (Exception ignored) { }
        try { if (server != null) server.close(); } catch (Exception ignored) { }
        super.onDestroy();
    }
}
