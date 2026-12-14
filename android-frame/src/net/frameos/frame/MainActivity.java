package net.frameos.frame;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.Network;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.MemoryFile;
import android.provider.Settings;
import android.system.Os;
import android.util.Log;
import android.view.MotionEvent;
import android.view.OrientationEventListener;
import android.view.Surface;
import android.view.View;
import android.view.WindowManager;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.RandomAccessFile;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.security.SecureRandom;
import java.util.Calendar;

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
    private static final String TAG = "FrameOSFrame";
    private static final int HEADER_WORDS = 8;
    private static final int SLOTS = 3;
    private static final int SHM_SLOTS = 2;   // what the driver publishes into
    private static final String SOCKET_NAME = "frameos-input";
    // The runtime takes the frame's fd from this one (jni/frameosshm.c): an
    // inherited fd is impossible, since Android closes every fd but 0/1/2 when
    // it spawns a process.
    private static final String SHM_SOCKET = "frameos-shm";
    // The runtime logs into logcat: a ring buffer in RAM that rotates itself.
    // A file would live on the flash, and a tmpfs needs root.
    private static final String RUNTIME_TAG = "FrameOS";

    static {
        try {
            System.loadLibrary("frameosshm");
        } catch (Throwable t) {
            Log.w(TAG, "no libframeosshm: the runtime writes frame.bin instead");
        }
    }
    private static native int sendFd(FileDescriptor socket, int fd, String msg);

    /** The region, mapped read-only here: `jni/frameosshm.c`. */
    private static native ByteBuffer mapFrameRegion(int fd, int length);

    private final Object lock = new Object();
    private final Bitmap[] slots = new Bitmap[SLOTS];
    private final boolean[] busy = new boolean[SLOTS];
    private final int[] slotRotate = new int[SLOTS];   // the turn of that picture
    // The picture lives in an ashmem region this app owns and the runtime maps
    // by the inherited fd: RAM only, no file on the frame's flash, and no root
    // for either side. `frameFd` is a dup so nothing closes it behind the map.
    private MemoryFile frameMemory;
    private int frameFd = -1;
    private int frameBytes;
    private ByteBuffer frameMap;
    private int newest = -1;           // a published frame the view has not drawn
    private volatile int lastSlot = -1; // the last frame that reached the screen
    private boolean running = true;
    private volatile int width = 1280, height = 800;      // the picture (scene canvas)
    private volatile int rotate = 0;                      // the picture's turn
    private volatile int requestedRotate = -1;            // the last rotate asked for
    private volatile int deviceRotate = -1;               // the settled physical angle
    private volatile long lastRotateMs;                   // when the last save landed
    // The canvas the runtime draws on and measures touches against: frame.json's
    // width/height, which may be smaller than the panel (the app scales the
    // picture up). 0 until the file is read.
    private volatile int canvasW, canvasH;

    private Frame view;
    private volatile OutputStream out;
    // The bound socket behind `server`: LocalServerSocket borrows its fd and
    // LocalSocket closes it when collected, which killed this app's input
    // socket with EBADF once the local went out of scope.
    private LocalSocket inputSocket;
    private LocalServerSocket server;
    private LocalServerSocket shmServer;
    private boolean served;
    private boolean drawnOnce;
    private volatile long reloadStartedMs;
    private volatile long lastNoFrameMs;
    private OrientationEventListener orientation;
    // The frame's accelerometer (docs/accelerometer.md): its readings to the
    // runtime as `a x y z`, so a scene falls the way the frame is tipped.
    // The raw accelerometer, not the system's filtered gravity: a shake is
    // the reading's jolt away from gravity, and the driver's gestures need it.
    private SensorManager sensorManager;
    private Sensor gravitySensor;
    private final SensorEventListener gravityListener = new SensorEventListener() {
        @Override public void onSensorChanged(SensorEvent event) {
            sendAccelerometer(event.values[0], event.values[1], event.values[2]);
        }
        @Override public void onAccuracyChanged(Sensor sensor, int accuracy) { }
    };
    private Runnable rotateRunnable;
    private volatile int pendingRotate = -1;
    private volatile String sessionCookie;
    private volatile boolean cloudStatusBusy;
    private final Object rotateLock = new Object();
    private volatile int retrySeconds = 3;
    // Back twice in a row leaves the app when it is not the home screen.
    private static final long BACK_EXIT_MS = 2000;
    private long lastBackAt = 0;
    // The frame's admin login. The password is minted on the first start and
    // kept in this app's own storage, as a Pi's setup script generates one:
    // a shipped constant is the same password on every frame.
    static final String ADMIN_USER = "admin";
    /** The password the first prototype wrote into every frame. */
    static final String DEFAULT_PASSWORD = "frameos";
    private String adminPass;

    // The panel's own settings (Panel.java). `rotate` is the one value that
    // must also reach the runtime: the scene is rendered at the turned size.
    private static final int AUTO = -1;
    private static final int UNSET = -2;
    // This panel's controller (gslX680) stops reporting after multi-finger
    // gestures (upstream's four-finger tap also never fires: it sees three),
    // so the panel opens on a one-finger hold in the top-left corner. The
    // corner is a finger's size, not a share of the screen: the frame's own
    // panel is 160 dpi (140 px is 22 mm) and a phone's is about 420 dpi,
    // where the same 140 px was an 8 mm corner nobody could hit.
    private static final int ADMIN_CORNER_DP = 140;
    private static final long ADMIN_HOLD_MS = 900;
    private int adminCorner;
    private SharedPreferences prefs;
    private int storedRotate = AUTO;
    private Panel panel;
    // The night hours dim the panel to its lowest step, 1/255; the day
    // brightness stays the panel's slider. The task wakes once a minute to
    // catch the boundary, not to reapply.
    private static final float NIGHT_BRIGHTNESS = 1f / 255f;
    private static final long NIGHT_TICK_MS = 60000;
    private Handler nightHandler;
    private Runnable nightTask;
    private boolean nightActive;
    private volatile int lastFps;
    private volatile long lastFrameMs;

    // The four-finger tap: the peak finger count of the gesture running now,
    // and whether it already belongs to the panel (its touches are eaten).
    private Runnable holdTask;
    private float holdX, holdY;
    // chroot takes seconds to show up in pidof, and both the app start and the
    // watchdog can look at an empty pidof meanwhile. While a start is pending
    // nothing else may start.
    private volatile boolean startPending;
    private volatile Process runtime;
    // What the frame is doing before its runtime exists: "" when there is one.
    private volatile boolean provisioning;
    private volatile String provisionStatus = "";
    // A wedged render loop keeps the process and its memory and stops writing
    // to logcat. Silence is the signal, but only when the runtime was not the
    // one asking to be left alone until its next render.
    private static final long STALL_MS = 180000;
    // A scene may sleep far longer than STALL_MS between renders (Word clock
    // 300 s, Year progress a day): its own `render:sleep ms=N` line is the
    // deadline, plus enough slack to render and speak again.
    private static final long SLEEP_SLACK_MS = 60000;
    private long lastLogSize = -1;
    private long lastLogChangeMs;
    private volatile long sleepUntilMs;   // the runtime's own next-render time
    private volatile long runtimeBytes;   // what the runtime has said so far

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("frame", MODE_PRIVATE);
        adminCorner = Math.round(ADMIN_CORNER_DP * getResources().getDisplayMetrics().density);
        // The window takes the device's own side up, not a landscape one: a
        // phone held the way a phone is held would show the whole frame on its
        // side (the Moto, 2026-12-03). A frame's display never turns under this
        // activity, so it keeps the side it has.
        int turn = getWindowManager().getDefaultDisplay().getRotation();
        if (turn == Surface.ROTATION_90 || turn == Surface.ROTATION_270) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        }
        // Before anything binds a socket or starts a runtime: a second instance
        // takes the frame from the first, which stops first.
        takeOverFrame();
        android.content.IntentFilter zones = new android.content.IntentFilter(Intent.ACTION_TIMEZONE_CHANGED);
        // A protected broadcast: only the system sends it, and only it is let in.
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(timeZoneChanged, zones, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(timeZoneChanged, zones);
        }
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
        applyBrightness(brightness());
        applyNight();
        startNightClock();
        applyKeepOn(prefs.getBoolean("keepOn", true));
        ensureInput();
        openFrameMemory();
        if (frameFd >= 0) new Thread(this::serveShm, "frame-shm").start();
        startRuntime();
        new Thread(this::watchRuntime, "frame-watchdog").start();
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
        sensorManager = (SensorManager) getSystemService(SENSOR_SERVICE);
        if (sensorManager != null) {
            gravitySensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        }
        if (gravitySensor == null) {
            Log.w(TAG, "no accelerometer: scenes cannot tip the frame");
        }
        if (storedRotate >= 0) {
            // A fixed angle is the truth from the first moment: no sensor, and
            // no wait for one to settle. The save retries until the runtime is up.
            deviceRotate = storedRotate;
            requestRotate(storedRotate);
        }
    }

    /**
     * The runtime is this app's own child: a native bionic binary from the
     * APK, no root and no rootfs. It gets the panel size in its config, the
     * frame's ashmem fd over a socket, and nothing else.
     */
    private void startRuntime() {
        synchronized (lock) {
            if (startPending || provisioning) return;
            startPending = true;
        }
        sleepUntilMs = 0;   // the previous runtime's wait says nothing about this one
        new Thread(() -> {
            try {
                stopRuntime();
                File files = getFilesDir();
                File boot = new File(files, "boot");
                File tmp = new File(files, "tmp");
                new File(files, "ao").mkdirs();
                boot.mkdirs();
                tmp.mkdirs();
                if (!extractRuntime(files)) return;
                // The runtime refuses to boot without it, and a frame that was
                // never configured (or lost its file) still has to come up.
                if (!Provision.ready(files)) {
                    provisioning = true;
                    try {
                        Provision.writeConfig(files, panelWidth(), panelHeight(),
                                java.util.TimeZone.getDefault().getID(), adminPassword(),
                                Provision.deviceName(this), Provision.lanAddress(this));
                    } catch (Exception e) {
                        Log.e(TAG, "frame.json: " + e);
                        provisionStatus = "no config: " + e;
                        return;
                    } finally {
                        provisioning = false;
                    }
                } else {
                    // A frame provisioned by the first version: public API and
                    // the same password everywhere. Upgraded once; the runtime
                    // mints the API key at this start.
                    try {
                        Provision.upgradeConfig(files, adminPassword());
                    } catch (Exception e) {
                        Log.w(TAG, "frame.json access: " + e);
                    }
                }
                // Before the runtime reads the file: the device's name and zone,
                // while the frame has not been given ones of its own.
                try {
                    if (Provision.syncSize(files, panelWidth(), panelHeight())) {
                        // A new canvas is a new picture: the runtime reads it
                        // when it starts, just below.
                        storedRotate = AUTO;
                        prefs.edit().putInt("rotate", AUTO).apply();
                    }
                    String zone = java.util.TimeZone.getDefault().getID();
                    String name = Provision.deviceName(this);
                    prefs.edit()
                            .putString("syncedName", Provision.syncName(files, name,
                                    prefs.getString("syncedName", "")))
                            .putString("syncedTimeZone", Provision.syncTimeZone(files, zone,
                                    prefs.getString("syncedTimeZone", "")))
                            .putString("syncedFrameHost", Provision.syncHost(files,
                                    Provision.lanAddress(this)))
                            .apply();
                } catch (Exception e) {
                    Log.w(TAG, "frame.json sync: " + e);
                }
                ProcessBuilder pb = new ProcessBuilder(runtimePath());
                // The runtime's own relative paths (./state, ./assets, a scene's
                // relative image folder) are the Pi's /srv here: the app's files.
                pb.directory(files);
                pb.environment().put("FRAMEOS_ANDROID_DIR", new File(files, "ao").getPath());
                pb.environment().put("FRAMEOS_CONFIG", new File(boot, "frame.json").getPath());
                pb.environment().put("FRAMEOS_SCENES_JSON", new File(boot, "scenes.json").getPath());
                // /tmp does not exist on Android, and the runtime's temp files
                // (spools, image decodes) live on the app's own storage.
                pb.environment().put("TMPDIR", tmp.getPath());
                // OpenSSL is loaded at run time by soname, and the cloud key's
                // Ed25519 dlopens libcrypto by path: both travel in the APK's
                // lib/<abi>/ and are unpacked by the installer.
                String nativeDir = getApplicationInfo().nativeLibraryDir;
                pb.environment().put("LD_LIBRARY_PATH", nativeDir);
                pb.environment().put("FRAMEOS_LIBCRYPTO_PATH", nativeDir + "/libcrypto.so");
                // Android's anchors are MD5-named, which OpenSSL 3 will not
                // look up in a directory: one bundle, and the runtime loads it.
                File ca = writeCertBundle(files);
                if (ca != null) pb.environment().put("FRAMEOS_CA_FILE", ca.getPath());
                pb.redirectErrorStream(true);
                Process started = pb.start();
                runtime = started;
                if (!running) {
                    // Another instance took the frame while this one was
                    // spawning: its runtime is not ours to leave behind.
                    stopRuntime();
                    return;
                }
                new Thread(() -> pumpRuntime(started), "frame-log").start();
                Log.i(TAG, "runtime pid " + runtimePid() + ", fd " + frameFd);
            } catch (Exception e) {
                Log.e(TAG, "runtime start failed: " + e);
            } finally {
                synchronized (lock) { startPending = false; }
            }
        }, "frame-runtime").start();
    }

    /** Drains the runtime's output into logcat, counting it for the watchdog. */
    private void pumpRuntime(Process p) {
        long bytes = 0;
        runtimeBytes = 0;
        try (BufferedReader in = new BufferedReader(
                new InputStreamReader(p.getInputStream()), 8192)) {
            String line;
            while ((line = in.readLine()) != null) {
                bytes += line.length() + 1;
                runtimeBytes = bytes;
                long asleep = sleepMs(line);
                if (asleep > 0) sleepUntilMs = System.currentTimeMillis() + asleep + SLEEP_SLACK_MS;
                Log.i(RUNTIME_TAG, line.length() > 2000 ? line.substring(0, 2000) : line);
            }
        } catch (Exception e) {
            Log.w(TAG, "runtime output: " + e);
        }
    }

    private boolean runtimeAlive() {
        return alive(runtime);
    }

    /** The wait a `render:sleep` line announces, or 0 for any other line. */
    private static long sleepMs(String line) {
        int at = line.indexOf("\"render:sleep\"");
        if (at < 0) return 0;
        at = line.indexOf("\"ms\":", at);
        if (at < 0) return 0;
        int end = at + 5;
        while (end < line.length()
                && (Character.isDigit(line.charAt(end)) || line.charAt(end) == '.')) end++;
        try {
            return (long) Double.parseDouble(line.substring(at + 5, end));
        } catch (Exception notANumber) {
            return 0;
        }
    }

    /** `Process.isAlive` is API 26; `exitValue` throws while the process runs. */
    private static boolean alive(Process p) {
        if (p == null) return false;
        try {
            p.exitValue();
            return false;
        } catch (IllegalThreadStateException running) {
            return true;
        }
    }

    private int runtimePid() {        Process p = runtime;
        try {
            // The concrete class the framework spawns is its own; the pid is a
            // field of it, not of java.lang.Process.
            java.lang.reflect.Field f = p.getClass().getDeclaredField("pid");
            f.setAccessible(true);
            return (Integer) f.get(p);
        } catch (Exception e) {
            Log.w(TAG, "no pid of " + p.getClass().getName() + ": " + e);
            return -1;
        }
    }

    /**
     * The runtime, the OpenSSL libraries it dlopens and the JNI piece travel in
     * the APK as native libraries the installer extracts: nativeLibraryDir is
     * the one place Android 10 and later run code from, and a file there is
     * read-only, which Android 14's dynamic code loading wants. Only the
     * default scene's picture is still an asset, unpacked on start when the
     * APK is newer than the last unpack (so an update replaces it, and a
     * same-size rebuild is not missed).
     */
    private boolean extractRuntime(File files) {
        File stamp = new File(files, "runtime.stamp");
        String version;
        try {
            version = String.valueOf(getPackageManager()
                    .getPackageInfo(getPackageName(), 0).lastUpdateTime);
        } catch (Exception e) {
            version = String.valueOf(System.currentTimeMillis());
        }
        if (version.equals(readSmallFile(stamp))
                && new File(files, "assets/bird.png").isFile()) return true;
        // Builds from before the move left these in the app's own storage: the
        // installer's are what runs now, and 40+ MB is not kept twice.
        new File(files, "bin/frameos").delete();
        new File(files, "lib/libssl.so").delete();
        new File(files, "lib/libcrypto.so").delete();
        new File(files, "assets").mkdirs();
        // The default scene's first picture (src/scenes/default.nim).
        extract("frameos/bird.png", new File(files, "assets/bird.png"));
        // A new frame's own scene (hint/scenes.json beside this source): the
        // first screen, written before the runtime's first start. A frame that
        // already has a scene set (a plane pushed one) is left alone.
        File scenes = new File(files, "boot/scenes.json");
        // The hint is this app's own scene: a new APK replaces it, so a fix to
        // its words or sizes reaches a frame that already has it. A scene set a
        // plane pushed another id, and is left alone.
        if (!scenes.isFile() || Provision.isHintScene(files)) {
            extract("frameos/scenes.json", scenes);
        }
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(stamp)) {
            out.write(version.getBytes("UTF-8"));
        } catch (Exception e) {
            Log.w(TAG, "runtime stamp: " + e);
        }
        return true;
    }

    /**
     * The system trust anchors as one PEM file. Android keeps them in
     * /system/etc/security/cacerts named by their old (MD5) subject hash;
     * OpenSSL 3 hashes a CA directory by SHA1, so loading that directory
     * silently trusts nothing. Written once; a system update is not expected
     * on a frame.
     */
    private File writeCertBundle(File files) {
        File bundle = new File(files, "etc/ssl/certs/ca-certificates.crt");
        if (bundle.length() > 0) return bundle;
        File[] certs = new File("/system/etc/security/cacerts").listFiles();
        if (certs == null || certs.length == 0) return null;
        File dir = bundle.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) return null;
        try (OutputStream out = new java.io.FileOutputStream(bundle)) {
            byte[] buffer = new byte[8192];
            for (File cert : certs) {
                try (InputStream in = new FileInputStream(cert)) {
                    int got;
                    while ((got = in.read(buffer)) > 0) out.write(buffer, 0, got);
                }
                out.write('\n');
            }
            Log.i(TAG, "ca bundle: " + certs.length + " anchors");
            return bundle;
        } catch (Exception e) {
            Log.w(TAG, "ca bundle: " + e);
            return null;
        }
    }

    private boolean extract(String asset, File target) {
        try {
            // A previous unpack left the file read-only (setReadable below), so
            // a new one cannot be written over it: EACCES on the second install.
            if (target.exists() && !target.delete()) {
                target.setWritable(true, true);
            }
            try (InputStream from = getAssets().open(asset);
                 OutputStream to = new java.io.FileOutputStream(target)) {
                byte[] buffer = new byte[65536];
                int got;
                while ((got = from.read(buffer)) > 0) to.write(buffer, 0, got);
            }
            target.setReadable(true, true);
            target.setExecutable(true, true);
            Log.i(TAG, "unpacked " + asset + " (" + target.length() + " bytes)");
            return true;
        } catch (Exception e) {
            Log.e(TAG, "asset " + asset + ": " + e);
            return false;
        }
    }

    private void stopRuntime() {
        Process p = runtime;
        if (p != null) {
            p.destroy();
            runtime = null;
        }
        // destroy() reaches the runtime itself now (it is our direct child),
        // but a stray from an earlier crash is still ours to kill: two of them
        // draw into the same region and the panel shows both.
        killRuntimes();
    }

    /** Where the installer put the runtime: the one place Android executes. */
    private String runtimePath() {
        return new File(getApplicationInfo().nativeLibraryDir, "libframeosrt.so").getPath();
    }

    /** The command line every process of ours has: the app's runtime binary. */
    private String runtimeCommand() {
        return runtimePath();
    }

    /** Every process of ours whose path is the runtime, ours to kill or not. */
    private void killRuntimes() {
        String prefix = runtimeCommand();
        File[] entries = new File("/proc").listFiles();
        if (entries == null) return;
        for (File entry : entries) {
            int pid;
            try {
                pid = Integer.parseInt(entry.getName());
            } catch (NumberFormatException notAPid) {
                continue;
            }
            if (pid == android.os.Process.myPid()) continue;
            String command = readSmallFile(new File(entry, "cmdline"));
            // The runtime is the whole command line; nothing else of ours
            // starts with that path.
            if (command == null || !command.startsWith(prefix)) continue;
            try {
                Os.kill(pid, android.system.OsConstants.SIGKILL);
                Log.w(TAG, "killed a stray runtime " + pid);
            } catch (Exception e) {
                Log.w(TAG, "kill " + pid + ": " + e);
            }
        }
    }

    private static String readSmallFile(File file) {
        try (InputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[4096];
            int got = in.read(buffer);
            if (got <= 0) return null;
            return new String(buffer, 0, got).replace('\0', ' ').trim();
        } catch (Exception e) {
            return null;
        }
    }

    /** How many runtimes of ours are alive right now. */
    private int countRuntimes() {
        int count = 0;
        String prefix = runtimeCommand();
        File[] entries = new File("/proc").listFiles();
        if (entries == null) return 0;
        for (File entry : entries) {
            try {
                Integer.parseInt(entry.getName());
            } catch (NumberFormatException notAPid) {
                continue;
            }
            String command = readSmallFile(new File(entry, "cmdline"));
            if (command != null && command.startsWith(prefix)) count++;
        }
        return count;
    }

    /**
     * Keeps the runtime alive: a runtime that quits on its own `restart` event
     * is simply started again, and a wedged one is caught by silence (its
     * output stops; every render cycle writes a line) or by memory growth on a
     * 1 GB frame with no swap.
     */
    private void watchRuntime() {
        int high = 0;
        while (running) {
            sleep(15000);
            if (!running) return;
            if (!alive(runtime) || countRuntimes() != 1) {
                // A stray runtime (or two of them) is not something to reason
                // about: keep exactly one.
                if (countRuntimes() > 1) Log.w(TAG, "more than one runtime, keeping one");
                high = 0;
                lastLogChangeMs = System.currentTimeMillis();
                startRuntime();
                continue;
            }
            long nowMs = System.currentTimeMillis();
            long size = runtimeBytes;
            if (size != lastLogSize) {
                lastLogSize = size;
                lastLogChangeMs = nowMs;
            } else if (nowMs - lastLogChangeMs > STALL_MS && nowMs > sleepUntilMs) {
                Log.w(TAG, "runtime silent for " + (nowMs - lastLogChangeMs) / 1000 + " s, restarting");
                stopRuntime();
                high = 0;
                lastLogChangeMs = nowMs;
                startRuntime();
                continue;
            }
            long kb = rssKb(runtimePid());
            high = kb > 420000 ? high + 1 : 0;
            if (high >= 2) {
                Log.w(TAG, "runtime wedged at " + kb + " KB, restarting");
                stopRuntime();
                high = 0;
                startRuntime();
            }
        }
    }

    /** The runtime's resident size: it is our child, so /proc is readable. */
    private static long rssKb(int pid) {
        if (pid <= 0) return 0;
        try (BufferedReader in = new BufferedReader(
                new InputStreamReader(new FileInputStream("/proc/" + pid + "/statm")))) {
            String[] parts = in.readLine().trim().split(" ");
            return Long.parseLong(parts[1]) * 4;   // pages, 4 KB each
        } catch (Exception e) {
            return 0;
        }
    }

    // The device's zone can change while the frame runs (Settings, a network
    // time zone). The frame's clock follows at once, unless the zone on the
    // frame is one a person set: `Provision.follows` says which.
    private final android.content.BroadcastReceiver timeZoneChanged =
            new android.content.BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            String zone = intent == null ? null : intent.getStringExtra(Intent.EXTRA_TIMEZONE);
            if (zone == null || zone.trim().isEmpty()) zone = java.util.TimeZone.getDefault().getID();
            applyDeviceTimeZone(zone.trim());
        }
    };

    // One instance owns the frame: its runtime, its ashmem and the two sockets
    // it serves. A relaunch (a new Home task, Android starting this activity
    // again) makes a second instance while the first is still alive, and two
    // of them each counted two runtimes, each killed the other's and only one
    // could bind @frameos-input — the frame sat black in a restart loop
    // (2026-12-03). The newest instance takes the frame; the one before it
    // lets go before the new one binds anything.
    private static MainActivity owner;
    private static final Object ownerLock = new Object();

    /** The newest instance takes the frame; the one before it lets go. */
    private void takeOverFrame() {
        MainActivity previous;
        synchronized (ownerLock) {
            previous = owner;
            owner = this;
        }
        if (previous != null && previous != this) previous.retire();
    }

    /** Stop what only the frame's one instance may run. */
    private void retire() {
        Log.i(TAG, "another instance took the frame");
        running = false;
        if (nightHandler != null) nightHandler.removeCallbacks(nightTask);
        stopRuntime();
        try { if (server != null) server.close(); } catch (Exception ignored) { }
        try { if (inputSocket != null) inputSocket.close(); } catch (Exception ignored) { }
        try { if (shmServer != null) shmServer.close(); } catch (Exception ignored) { }
        if (orientation != null) orientation.disable();
        if (sensorManager != null) sensorManager.unregisterListener(gravityListener);
    }

    @Override protected void onResume() {
        super.onResume();
        // A window boundary may have passed while the frame was away.
        applyNight();
        if (orientation != null && storedRotate < 0 && orientation.canDetectOrientation()) {
            orientation.enable();
        }
        if (sensorManager != null && gravitySensor != null) {
            sensorManager.registerListener(gravityListener, gravitySensor, SensorManager.SENSOR_DELAY_GAME);
        }
    }

    @Override protected void onPause() {
        if (orientation != null) orientation.disable();
        if (sensorManager != null) sensorManager.unregisterListener(gravityListener);
        super.onPause();
    }

    // ---------------------------------------------------------- the network

    /**
     * A device zone change under a running frame: frame.json is left to the
     * runtime, which owns it; the change goes through its own admin API, so the
     * frame applies it without a restart. Nothing happens for a zone a person
     * set on the frame, and nothing when the runtime is not up yet: the next
     * start's sync writes it.
     */
    private void applyDeviceTimeZone(String zone) {
        if (zone.isEmpty()) return;
        new Thread(() -> {
            try {
                String last = prefs.getString("syncedTimeZone", "");
                String current = Provision.timeZone(getFilesDir());
                if (current.equals(zone)) return;
                if (!Provision.follows(current, last)) return;
                int code = postFrame("", "{\"timezone\":\"" + jsonEscape(zone) + "\"}");
                if (code == 200) {
                    prefs.edit().putString("syncedTimeZone", zone).apply();
                    Log.i(TAG, "time zone " + zone + " applied");
                }
            } catch (Exception e) {
                Log.w(TAG, "time zone " + zone + ": " + e);
            }
        }, "frame-zone").start();
    }

    /** What the panel says about the network: SSID and address, or nothing. */
    String networkState() {
        try {
            ConnectivityManager cm =
                    (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            Network network = cm.getActiveNetwork();
            LinkProperties properties = network == null ? null : cm.getLinkProperties(network);
            if (properties == null) return "offline";
            StringBuilder text = new StringBuilder();
            String ssid = null;
            WifiManager wifi = (WifiManager) getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wifi != null) {
                WifiInfo info = wifi.getConnectionInfo();
                if (info != null && info.getSSID() != null
                        && !info.getSSID().contains("unknown")) {
                    ssid = info.getSSID().replace("\"", "");
                }
            }
            text.append(ssid == null ? "network" : "wifi ").append(ssid == null ? "" : ssid);
            for (android.net.LinkAddress link : properties.getLinkAddresses()) {
                String host = link.getAddress().getHostAddress();
                if (!host.contains(":")) text.append(' ').append(host);
            }
            return text.toString().trim();
        } catch (Exception e) {
            return "network ?";
        }
    }

    /**
     * The frame page's link, the access key included: what a browser on the
     * same network opens. Empty while the runtime has not started or the
     * frame has no IPv4 address yet.
     */
    String frameUrl() {
        String origin = frameOrigin();
        if (origin.isEmpty()) return "";
        String key = frameAccessKey();
        return origin + (key.isEmpty() ? "/" : "/c?k=" + key);
    }

    /** `http://<the frame's IPv4>:8787`; empty until it has an address. */
    private String frameOrigin() {
        String host = null;
        try {
            ConnectivityManager cm =
                    (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            Network network = cm.getActiveNetwork();
            LinkProperties properties = network == null ? null : cm.getLinkProperties(network);
            if (properties != null) {
                for (android.net.LinkAddress link : properties.getLinkAddresses()) {
                    String address = link.getAddress().getHostAddress();
                    if (!address.contains(":")) { host = address; break; }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "no address: " + e);
        }
        return host == null ? "" : "http://" + host + ":8787";
    }

    void openWifiSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));
        } catch (Exception e) {
            Log.w(TAG, "wifi settings: " + e);
        }
    }

    // ------------------------------------------------------------ the frame

    /**
     * The picture's memory: an ashmem region this app owns, sized for the panel
     * and mapped here read-only. The runtime inherits the fd and maps the same
     * pages (`FRAMEOS_ANDROID_SHM_FD` in the driver), so a frame is RAM and
     * nothing else: no file to create, chmod or share a path to, and no root.
     */
    private void openFrameMemory() {
        // Two slots, the driver's own count; a turned scene has the panel's
        // pixels either way. The size is the display's, not the default
        // 1280x800 the config starts with: the region is created before the
        // first layout, and a region smaller than the panel is refused by the
        // runtime (left black).
        android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
        // The physical panel, not this activity's window: on a foldable the
        // window can be the folded screen at create time, and a region smaller
        // than the panel is refused by the runtime.
        getWindowManager().getDefaultDisplay().getRealMetrics(dm);
        long panelPixels = (long) Math.max(1, dm.widthPixels) * Math.max(1, dm.heightPixels);
        int bytes = (int) (HEADER_WORDS * 4 + SHM_SLOTS * panelPixels * 2);
        frameBytes = bytes;
        try {
            // The frame's slot number: above anything the framework hands out
            // here, so dup2 leaves it off the close-on-exec list and the
            // runtime inherits it.
            frameFd = 300;
            while (new File("/proc/self/fd/" + frameFd).exists()) frameFd++;
            // The region stays ashmem: a frame is RAM, never a file written to
            // the flash. Java cannot map it on Android 10+ (the MemoryFile
            // reports size 0, and a channel is read-only or write-only), so the
            // mapping is the app's one native call: jni/frameosshm.c.
            frameMemory = new MemoryFile("frameos-frame", bytes);
            // Never purged: a region the system may reclaim under pressure
            // would read back as zeros, and the runtime would be drawing into
            // pages the app no longer shares.
            frameMemory.allowPurging(false);
            FileDescriptor fd = (FileDescriptor) MemoryFile.class
                    .getMethod("getFileDescriptor").invoke(frameMemory);
            Os.dup2(fd, frameFd);
            frameMap = mapFrameRegion(frameFd, bytes);
            if (frameMap == null) throw new java.io.IOException("mapFrameRegion");
            frameMap.order(ByteOrder.LITTLE_ENDIAN);
            Log.i(TAG, "ashmem " + bytes + " bytes, fd " + frameFd);
        } catch (Exception e) {
            Log.w(TAG, "ashmem failed, the runtime falls back to frame.bin: " + e);
            frameMap = null;
            frameFd = -1;
        }
    }

    /**
     * Hands the frame's region to the runtime: the fd travels in SCM_RIGHTS
     * with its size, on a socket of its own so the touch stream stays a stream
     * of lines.
     */
    private void serveShm() {
        try {
            shmServer = new LocalServerSocket(SHM_SOCKET);
        } catch (Exception e) {
            Log.w(TAG, "no shm socket: " + e);
            return;
        }
        while (running) {
            try (LocalSocket peer = shmServer.accept()) {
                if (frameFd < 0) continue;
                FileDescriptor fd = (FileDescriptor) LocalSocket.class
                        .getMethod("getFileDescriptor").invoke(peer);
                int sent = sendFd(fd, frameFd, String.valueOf(frameBytes));
                Log.i(TAG, "frame fd " + frameFd + " -> runtime (" + sent + " bytes)");
            } catch (Throwable e) {
                Log.w(TAG, "shm peer: " + e);
            }
        }
    }

    private void readLoop() {
        ByteBuffer map = null;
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
                // 0 is a region a runtime has just set up and not drawn into
                // yet (it continues a previous count on a restart, so a live
                // picture is never 0). Anything else is a picture to draw:
                // adopting it as "seen" left the panel black when the runtime
                // rendered before this thread mapped (the Moto, 57 ms against
                // ~150), until the scene's next frame — an hour for a clock.
                if (slotSeq == 0 || slotSeq == seen) { sleep(3); continue; }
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
                boolean turned = rot != rotate;
                rotate = rot;
                if (turned && panel != null && panel.getVisibility() == View.VISIBLE) {
                    view.post(this::applyPanelRotation);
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
                int shown = lastSlot >= 0 ? lastSlot : newest;
                int bw = shown >= 0 && slots[shown] != null ? slots[shown].getWidth() : 0;
                int bh = shown >= 0 && slots[shown] != null ? slots[shown].getHeight() : 0;
                Log.i(TAG, "fps=" + frames + " touch=" + (out != null)
                        + " rotate=" + rotate + " device=" + deviceRotate
                        + " slot=" + (shown >= 0 ? slotRotate[shown] : -1)
                        + " bitmap=" + bw + "x" + bh);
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

    /**
     * The canvas from `boot/frame.json`: the runtime draws a scene at this size
     * and measures a touch across it, and the app may be showing that canvas
     * enlarged (640x400 on a 1280x800 panel). Read once per connection.
     */
    private void readCanvas() {
        try {
            File file = new File(new File(getFilesDir(), "boot"), "frame.json");
            byte[] raw = new byte[(int) file.length()];
            try (java.io.FileInputStream in = new java.io.FileInputStream(file)) {
                int read = in.read(raw);
                if (read <= 0) return;
                raw = java.util.Arrays.copyOf(raw, read);
            }
            String json = new String(raw, "UTF-8");
            java.util.regex.Matcher w = java.util.regex.Pattern
                    .compile("\"width\"\\s*:\\s*(\\d+)").matcher(json);
            java.util.regex.Matcher h = java.util.regex.Pattern
                    .compile("\"height\"\\s*:\\s*(\\d+)").matcher(json);
            if (w.find() && h.find()) {
                canvasW = Integer.parseInt(w.group(1));
                canvasH = Integer.parseInt(h.group(1));
                Log.i(TAG, "canvas " + canvasW + "x" + canvasH);
            }
        } catch (Exception e) {
            Log.w(TAG, "frame.json size: " + e);
        }
    }

    private ByteBuffer mapFrame(int headerBytes) {
        try {
            ByteBuffer map = frameMap != null
                    ? frameMap.duplicate().order(ByteOrder.LITTLE_ENDIAN)
                    : mapFrameFile(headerBytes);
            if (map == null) return null;
            if (map.getInt(0) != 0x464D5241) return null;  // the driver is not up yet
            width = map.getInt(4);
            height = map.getInt(8);
            Log.i(TAG, "frame " + width + "x" + height + (frameMap != null ? " in ashmem" : " from frame.bin"));
            // The runtime is up (it wrote the file): a fixed angle the first
            // save could not deliver yet is sent now, not left to the backoff.
            // The picture's turn has to match how the frame hangs: a fixed
            // angle from the panel, or the accelerometer in Auto. Checked when
            // the picture first appears too, not only when the sensor moves —
            // a restored or older frame.json can carry a different angle and
            // the frame would simply sit on its side.
            int wanted = storedRotate >= 0 ? storedRotate : deviceRotate;
            if (wanted >= 0 && requestedRotate != wanted && map.getInt(24) != wanted) {
                requestRotate(wanted);
            }
            synchronized (lock) {
                for (int i = 0; i < SLOTS; i++) {
                    if (slots[i] == null || slots[i].getWidth() != width
                            || slots[i].getHeight() != height) {
                        slots[i] = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565);
                    }
                }
            }
            readCanvas();   // the touch is measured across frame.json's canvas
            return map;
        } catch (Exception e) {
            Log.w(TAG, "map failed: " + e);
            return null;
        }
    }

    /** The stand's fallback: a runtime with no region passed writes a file. */
    private ByteBuffer mapFrameFile(int headerBytes) throws Exception {
        File file = new File(new File(getFilesDir(), "ao"), "frame.bin");
        if (!file.exists() || file.length() < headerBytes) return null;
        RandomAccessFile raf = new RandomAccessFile(file, "r");
        return raf.getChannel()
                .map(FileChannel.MapMode.READ_ONLY, 0, file.length())
                .order(ByteOrder.LITTLE_ENDIAN);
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
            int deg = displayRotate(w, h, cw, ch, host.frameRotate(slot));
            // The picture is the scene as it was drawn; the app turns it into
            // the panel. 90 and 270 swap the drawn dimensions, so after the
            // turn it covers the window exactly. Scale both ways: a scene
            // smaller than the panel is enlarged (nearest: no filter).
            int iw = (deg == 90 || deg == 270) ? h : w;
            int ih = (deg == 90 || deg == 270) ? w : h;
            float scale = Math.min(cw / (float) iw, ch / (float) ih);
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
        // LocalServerSocket leaks its socket when the bind fails (a restart can
        // find the abstract name still taken), and this loop retried every
        // 500 ms until the app hit EMFILE and stopped drawing. Bind a
        // LocalSocket we own, close it on failure, and back off.
        long backoff = 500;
        while (running && server == null) {
            LocalSocket bound = new LocalSocket();
            try {
                bound.bind(new LocalSocketAddress(SOCKET_NAME,
                        LocalSocketAddress.Namespace.ABSTRACT));
                inputSocket = bound;   // keeps the fd open for `server`
                server = new LocalServerSocket(bound.getFileDescriptor());
                Log.i(TAG, "input listening on @" + SOCKET_NAME);
            } catch (Exception e) {
                try { bound.close(); } catch (Exception ignored) { }
                Log.w(TAG, "input listen failed: " + e + ", retrying in " + backoff + " ms");
                sleep(backoff);
                backoff = Math.min(backoff * 2, 10000);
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
                // A listening socket that died never comes back on its own:
                // rebuild it instead of spinning on a dead fd.
                try { server.close(); } catch (Exception ignored) { }
                server = null;
                serveInput();
                return;
            }
        }
    }

    /**
     * The window is the panel: it is locked to the natural orientation and
     * never resized, so the finger is already a panel pixel. The runtime turns
     * it into a scene point with the frame's `rotate`. The finger keeps the id
     * Android gave it, so two fingers are two pointers in the scene.
     */
    void sendTouch(char kind, int index, MotionEvent event) {
        OutputStream stream = out;
        if (stream == null) { ensureInput(); return; }
        int w = view.getWidth(), h = view.getHeight();
        if (w <= 0 || h <= 0) return;
        // A finger that slid off the edge is reported outside the window; it is
        // clamped, never dropped: a dropped up leaves the scene holding a
        // pointer that never lets go.
        float x = Math.max(0, Math.min(w - 1, event.getX(index)));
        float y = Math.max(0, Math.min(h - 1, event.getY(index)));
        // A touch arrives in the view's pixels, and the runtime measures it
        // across the canvas it drew (frame.json's width/height) — that canvas
        // may be half the panel, and the runtime turns it by `rotate` itself.
        // Sending view pixels made every tap in the far half clamp to an edge.
        int cw = canvasW > 0 ? canvasW : w;
        int ch = canvasH > 0 ? canvasH : h;
        int bx = Math.min(cw - 1, (int) (x * cw / w));
        int by = Math.min(ch - 1, (int) (y * ch / h));
        try {
            stream.write((kind + " " + event.getPointerId(index) + " " + bx + " " + by + "\n").getBytes());
            stream.flush();
        } catch (Exception e) {
            Log.w(TAG, "touch failed: " + e);
            out = null;
        }
    }

    /** Every finger up at once: the window lost the touch stream. */
    void sendCancel() {
        OutputStream stream = out;
        if (stream == null) return;
        try {
            stream.write("c\n".getBytes());
            stream.flush();
        } catch (Exception e) {
            Log.w(TAG, "cancel failed: " + e);
            out = null;
        }
    }

    /**
     * The frame's accelerometer to the runtime (docs/accelerometer.md): gravity
     * in thousandths of g along the picture's axes. Android says which way is
     * down as the force on the device (x right, y up, z out of the screen) in
     * m/s²; the scene's y goes down and its z out of the glass, so x and z
     * flip, and the picture's own turn (`rotate`) takes the panel's axes to
     * the scene's. The runtime reads the latest one through frameos.accelerometer().
     */
    /**
     * The accelerometer as the sensor reads it, to the runtime as `a x y z`:
     * the force on the panel's axes (the display in its natural orientation:
     * x right, y down, z out of the glass), in thousandths of g. Android's y
     * points up, so it is the one axis turned. The runtime does the rest with
     * the ESP32's own rules (fos_motion.c): gravity, the picture's rotation,
     * the tilt, flick, shake and orientation gestures.
     */
    void sendAccelerometer(float x, float y, float z) {
        OutputStream stream = out;
        if (stream == null) return;
        if (Float.isNaN(x) || Float.isNaN(y) || Float.isNaN(z)) return;
        float scale = 1000f / 9.80665f;
        try {
            stream.write(("a " + Math.round(x * scale) + " " + Math.round(-y * scale)
                    + " " + Math.round(z * scale) + "\n").getBytes());
            stream.flush();
        } catch (Exception e) {
            Log.w(TAG, "accelerometer failed: " + e);
            out = null;
        }
    }

    void onTouch(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
                sendTouch('d', event.getActionIndex(), event);
                break;
            case MotionEvent.ACTION_MOVE:
                for (int i = 0; i < event.getPointerCount(); i++) sendTouch('m', i, event);
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
                sendTouch('u', event.getActionIndex(), event);
                break;
            case MotionEvent.ACTION_CANCEL:
                sendCancel();
                break;
            default: break;
        }
    }

    /**
     * A finger held still in the top-left corner for a moment: the panel. Read
     * before any child sees the event, so the same hold opens and closes it and
     * the picture never gets a tap meant for the panel. Nothing is consumed:
     * the touch still reaches the scene, and a hold over the panel's own rows
     * lands on the buttons only if the hold outlasted them.
     */
    private boolean adminGesture(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            cancelHold();
            if (event.getPointerCount() != 1
                    || !inPanelCorner(event.getX(), event.getY())) return false;
            holdX = event.getX();
            holdY = event.getY();
            holdTask = this::togglePanel;
            view.postDelayed(holdTask, ADMIN_HOLD_MS);
            return false;
        }
        if (action == MotionEvent.ACTION_MOVE) {
            if (holdTask != null) {
                float slop = 40 * getResources().getDisplayMetrics().density;
                float dx = event.getX() - holdX, dy = event.getY() - holdY;
                if (dx * dx + dy * dy > slop * slop) cancelHold();
            }
            return false;
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL
                || action == MotionEvent.ACTION_POINTER_DOWN) {
            cancelHold();
        }
        return false;
    }

    private void cancelHold() {
        if (holdTask != null) {
            view.removeCallbacks(holdTask);
            holdTask = null;
        }
    }

    // ------------------------------------------------------------- the panel

    void togglePanel() {
        if (panel.getVisibility() == View.VISIBLE) hidePanel(); else showPanel();
    }

    void showPanel() {
        applyPanelRotation();
        panel.refresh();
        panel.setVisibility(View.VISIBLE);
        refreshCloudStatus();
    }

    /**
     * The panel is read standing where the frame hangs, so it is turned with the
     * picture: laid out in the panel's own portrait room (its sides swapped)
     * and turned about its centre, which puts its box back on the window. The
     * surface, the runtime and the picture's canvas are untouched — only the
     * settings are drawn turned, and every button still takes its taps through
     * the same turn.
     */
    private void applyPanelRotation() {
        int cw = view.getWidth(), ch = view.getHeight();
        if (panel == null || cw == 0 || ch == 0) return;
        // The content's own turn: what the runtime packed it at, plus what
        // Frame.onDraw turns it by. The panel reads like the picture.
        int deg = panelTurn(cw, ch);
        boolean turned = deg == 90 || deg == 270;
        panel.setLayoutParams(new FrameLayout.LayoutParams(
                turned ? ch : cw, turned ? cw : ch, Gravity.CENTER));
        panel.setRotation(deg);
    }

    void hidePanel() {
        panel.setVisibility(View.GONE);
    }

    int storedRotation() { return storedRotate; }

    /**
     * The box the picture is drawn into before the turn — scale, left, top —
     * exactly as Frame.onDraw lays it out. The picture's own top-left corner is
     * (left, top) in the unrotated canvas.
     */
    float[] pictureBox(int cw, int ch) {
        int deg = (shownRotate() % 360 + 360) % 360;
        // The bitmap on the screen, not the size the header last named: the
        // two lag each other by a frame or a reload (2026-12-03).
        // The bitmap on the screen, else the window it fills: the header's size
        // is the scene's, not the picture's, and a picture that changed size
        // leaves the slot unset for a moment (the Moto's turn, 2026-12-03).
        Bitmap shown = bitmapShown();
        int w = Math.max(1, shown != null ? shown.getWidth() : cw);
        int h = Math.max(1, shown != null ? shown.getHeight() : ch);
        int iw = (deg == 90 || deg == 270) ? h : w;
        int ih = (deg == 90 || deg == 270) ? w : h;
        float scale = Math.min(cw / (float) iw, ch / (float) ih);
        return new float[]{scale, (cw - w * scale) / 2f, (ch - h * scale) / 2f};
    }

    /**
     * The turn that puts a picture into a window: its own sides decide whether
     * one is needed, the angle asked for says which way. A header can name an
     * angle the picture it packed no longer has (a canvas that changed at boot
     * left the Moto's picture un-turned in a portrait window: a band with black
     * bars above and below, 2026-12-03), so the pixels have the last word.
     */
    static int displayRotate(int w, int h, int cw, int ch, int asked) {
        int deg = ((asked % 360) + 360) % 360;
        boolean pictureWide = w >= h, windowWide = cw >= ch;
        if (pictureWide == windowWide) return deg == 180 ? 180 : 0;
        return deg == 270 ? 270 : 90;
    }

    /**
     * The turn of the picture on the screen now: a slot's own, not the newest
     * header's — after a reload the header can still say the old angle while
     * the picture it drew is turned (a frame.json rotate saved at start).
     */
    int shownRotate() {
        int slot = lastSlot >= 0 ? lastSlot : newest;
        int deg = slot >= 0 ? slotRotate[slot] : 0;
        return (deg % 360 + 360) % 360;
    }

    /**
     * The angle the scene was packed at: the one this app asked the runtime
     * for. The bitmap is canvas-sized with its content turned, so the
     * picture's own top-left sits at the bitmap corner this angle names.
     */
    int packRotate() {
        int deg = deviceRotate >= 0 ? deviceRotate : rotate;
        return (deg % 360 + 360) % 360;
    }

    /**
     * A touch in the picture's top-left corner: the corner a person sees, which
     * is the panel's own only while the picture is unturned. The turn is about
     * the window's centre, as Frame.onDraw turns the picture.
     */
    private boolean inPanelCorner(float x, float y) {
        float[] zone = cornerZone(view.getWidth(), view.getHeight());
        boolean inside = zone[2] > zone[0] && x >= zone[0] && x <= zone[2]
                && y >= zone[1] && y <= zone[3];
        return inside;
    }

    /**
     * The corner that takes a hold, in window pixels: the first screen's own
     * top-left, wherever the picture put it. The scene's corner sits at the
     * bitmap corner its pack angle names, and the bitmap itself is turned by
     * the angle Frame.onDraw draws it with, so both are applied — a band that
     * ignored one of them missed the box the scene drew (2026-12-03).
     */
    float[] cornerZone(int cw, int ch) {
        if (cw == 0 || ch == 0) return new float[]{0, 0, 0, 0};
        float[] box = pictureBox(cw, ch);
        float scale = box[0], left = box[1], top = box[2];
        Bitmap shown = bitmapShown();
        int bw = shown != null ? shown.getWidth() : cw;
        int bh = shown != null ? shown.getHeight() : ch;
        int drawTurn = displayRotate(bw, bh, cw, ch, shownRotate());
        // A bitmap whose sides stand like the window's arrived already packed,
        // turn inside it; one that stands the other way is the scene's own
        // space and the app turns it.
        int pack = ((bw >= bh) == (cw >= ch)) ? packRotate() : 0;
        boolean packed = pack == 90 || pack == 270;
        int sceneW = packed ? bh : bw, sceneH = packed ? bw : bh;
        float side = Math.min(sceneW, sceneH) * CORNER_SHARE;

        float x0, y0, x1, y1;
        switch (pack) {
            case 90:  x0 = bw - side; y0 = 0;      x1 = bw; y1 = side; break;
            case 180: x0 = bw - side; y0 = bh - side; x1 = bw; y1 = bh; break;
            case 270: x0 = 0; y0 = bh - side; x1 = side; y1 = bh; break;
            default:  x0 = 0; y0 = 0; x1 = side; y1 = side;
        }
        double rad = Math.toRadians(drawTurn);
        double cos = Math.cos(rad), sin = Math.sin(rad);
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        float[] xs = {x0, x1, x1, x0}, ys = {y0, y0, y1, y1};
        for (int i = 0; i < 4; i++) {
            float ux = left + xs[i] * scale, uy = top + ys[i] * scale;
            float dx = ux - cw / 2f, dy = uy - ch / 2f;
            float wx = (float) (dx * cos - dy * sin) + cw / 2f;
            float wy = (float) (dx * sin + dy * cos) + ch / 2f;
            minX = Math.min(minX, wx); maxX = Math.max(maxX, wx);
            minY = Math.min(minY, wy); maxY = Math.max(maxY, wy);
        }
        return new float[]{minX, minY, maxX, maxY};
    }

    /** The panel's own turn: what turns the picture's content in the window. */
    private int panelTurn(int cw, int ch) {
        Bitmap shown = bitmapShown();
        int bw = shown != null ? shown.getWidth() : cw;
        int bh = shown != null ? shown.getHeight() : ch;
        int drawTurn = displayRotate(bw, bh, cw, ch, shownRotate());
        int pack = ((bw >= bh) == (cw >= ch)) ? packRotate() : 0;
        return (pack + drawTurn) % 360;
    }

    private Bitmap bitmapShown() {
        int slot = lastSlot >= 0 ? lastSlot : newest;
        return slot >= 0 ? slots[slot] : null;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    /** The corner box: a share of the picture's shorter side. The first
     * screen's own app (hint/scenes.json) computes the same share. */
    static final float CORNER_SHARE = 0.40f;


    float brightness() { return prefs.getFloat("brightness", 0.8f); }

    boolean nightOn() { return prefs.getBoolean("nightOn", true); }

    int nightFrom() { return prefs.getInt("nightFrom", 23); }

    int nightTo() { return prefs.getInt("nightTo", 8); }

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
        // The panel is read the way the picture stands: turning one turns it.
        applyPanelRotation();
        panel.refresh();
    }

    void setBrightness(float value) {
        float level = Math.max(NIGHT_BRIGHTNESS, Math.min(1f, value));
        prefs.edit().putFloat("brightness", level).apply();
        applyBrightness(level);
    }

    void setNightOn(boolean on) {
        prefs.edit().putBoolean("nightOn", on).apply();
        applyNight();
        panel.refresh();
    }

    void setNightFrom(int hour) {
        prefs.edit().putInt("nightFrom", hour).apply();
        applyNight();
    }

    void setNightTo(int hour) {
        prefs.edit().putInt("nightTo", hour).apply();
        applyNight();
    }

    /**
     * The night window, which may cross midnight: the screen at its dimmest
     * inside it, the panel's own brightness outside. It is applied when the
     * state changes, so a hand on the brightness slider is not undone a minute
     * later; the clock only catches the boundary.
     */
    private void applyNight() {
        boolean night = isNight();
        if (night == nightActive) return;
        nightActive = night;
        if (night) {
            // 1/255 is below the panel's setting minimum (10/255 here): the
            // framework applies its minimum, and that is dim enough.
            applyBrightness(NIGHT_BRIGHTNESS);
        } else {
            applyBrightness(brightness());
        }
    }

    private boolean isNight() {
        if (!nightOn()) return false;
        int from = nightFrom(), to = nightTo();
        if (from == to) return false;
        int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        return from < to ? hour >= from && hour < to : hour >= from || hour < to;
    }

    private void startNightClock() {
        nightHandler = new Handler(Looper.getMainLooper());
        nightTask = () -> {
            applyNight();
            nightHandler.postDelayed(nightTask, NIGHT_TICK_MS);
        };
        nightHandler.postDelayed(nightTask, NIGHT_TICK_MS);
    }

    void setKeepOn(boolean on) {
        prefs.edit().putBoolean("keepOn", on).apply();
        applyKeepOn(on);
        panel.refresh();
    }

    /**
     * The panel's own size, before any turn: what frame.json has to say. The
     * real display, not the window — metrics leave out the status bar (752 of
     * the 800 on a frame that shows one) and the scene would be a strip.
     */
    private int panelWidth() {
        return Math.max(1, naturalSize().x);
    }

    private int panelHeight() {
        return Math.max(1, naturalSize().y);
    }


    /**
     * The panel as the device holds it when nothing turns the window: a phone
     * is portrait even while this activity is landscape, and a frame is the
     * side it was built. The scene's canvas is this, so the picture fills the
     * window without a turn of its own.
     */
    private android.graphics.Point naturalSize() {
        android.graphics.Point size = realSize();
        int turn = getWindowManager().getDefaultDisplay().getRotation();
        if (turn == Surface.ROTATION_90 || turn == Surface.ROTATION_270) {
            return new android.graphics.Point(size.y, size.x);
        }
        return size;
    }

    private android.graphics.Point realSize() {
        android.graphics.Point size = new android.graphics.Point();
        getWindowManager().getDefaultDisplay().getRealSize(size);
        return size;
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
        String provision = provisionStatus.isEmpty() ? "" : "provisioning " + provisionStatus + "\n";
        return provision + networkState() + "\n"
                + "scene " + width + "x" + height + ", rotate " + rotate + "\n"
                + lastFps + " fps, input " + (out != null ? "connected" : "not connected") + "\n"
                + fresh;
    }

    void redraw() {
        runtimeAction("/reload", "Redraw");
    }

    /**
     * The panel's "Link to cloud": the runtime's own device flow, started
     * through its admin API. The code and QR are drawn over the picture
     * (runner.nim), so the panel closes once the flow is running; the cloud
     * claims the frame when the code is approved in the account.
     */
    void linkCloud() {
        new Thread(() -> {
            String note;
            boolean awaiting = false;
            try {
                String cookie = sessionCookie;
                if (cookie == null) cookie = adminLogin();
                if (cookie == null) {
                    note = "Cloud link failed: the frame is still starting";
                } else {
                    sessionCookie = cookie;
                    JSONObject cloud = new JSONObject(
                            get("http://127.0.0.1:8787/api/cloud/status", cookie));
                    boolean connected = "connected".equals(cloud.optString("status"));
                    boolean managed = false;
                    JSONObject link = cloud.optJSONObject("link");
                    JSONArray scopes = link == null ? null : link.optJSONArray("scopes");
                    if (scopes != null) {
                        for (int i = 0; i < scopes.length(); i++) {
                            if ("frame:managed".equals(scopes.optString(i))) managed = true;
                        }
                    }
                    if (connected && managed) {
                        int code = post("http://127.0.0.1:8787/api/cloud/managed",
                                "{\"enabled\":true}", cookie);
                        note = code == 200 ? "Managed from FrameOS Cloud"
                                : "Cloud link failed: http " + code;
                    } else {
                        // A plain link is an account link, not a frame: the cloud
                        // has no frame row to show until it holds frame:managed.
                        if (connected) {
                            post("http://127.0.0.1:8787/api/cloud/disconnect", "{}", cookie);
                        }
                        int code = post("http://127.0.0.1:8787/api/cloud/connect",
                                "{\"scopes\":[\"frame:managed\"]}", cookie);
                        if (code == 401) sessionCookie = null;
                        awaiting = code == 200;
                        note = awaiting ? "Approve the code on the frame"
                                : "Cloud link failed: http " + code;
                    }
                }
            } catch (Exception e) {
                note = "Cloud link failed: " + e;
            }
            final String message = note;
            final boolean linked = awaiting;
            refreshCloudStatus();
            runOnUiThread(() -> {
                if (linked) hidePanel();
                Toast.makeText(this, message, Toast.LENGTH_LONG).show();
            });
        }, "cloud-link").start();
    }

    /** The panel's Cloud row: the link's state and the one action it allows. */
    void refreshCloudStatus() {
        if (cloudStatusBusy) return;
        cloudStatusBusy = true;
        new Thread(() -> {
            String line;
            String action;
            boolean canUnlink = false;
            try {
                String cookie = sessionCookie;
                if (cookie == null) cookie = adminLogin();
                if (cookie == null) {
                    line = "FrameOS is starting…";
                    action = "";
                } else {
                    sessionCookie = cookie;
                    JSONObject cloud = new JSONObject(
                            get("http://127.0.0.1:8787/api/cloud/status", cookie));
                    String status = cloud.optString("status", "disconnected");
                    if (cloud.optBoolean("backend_managed", false)) {
                        line = "Managed by a self-hosted backend";
                        action = "";
                    } else if ("connecting".equals(status)) {
                        line = "Waiting for the code to be approved";
                        action = "";
                    } else if ("connected".equals(status)
                            && "managed".equals(cloud.optString("mode", ""))) {
                        line = "Managed from FrameOS Cloud";
                        action = "";
                        canUnlink = true;
                    } else if ("connected".equals(status)) {
                        line = "Linked to FrameOS Cloud";
                        action = "Manage from cloud";
                        canUnlink = true;
                    } else {
                        line = "Not linked to FrameOS Cloud";
                        action = "Link to cloud";
                    }
                }
            } catch (Exception e) {
                line = "Cloud status unavailable";
                action = "Link to cloud";
            }
            cloudStatusBusy = false;
            final String message = line;
            final String label = action;
            final boolean unlinkable = canUnlink;
            runOnUiThread(() -> panel.cloudUpdated(message, label, unlinkable));
        }, "cloud-status").start();
    }

    /** The panel's Unlink, after its confirmation: leave the cloud altogether. */
    void unlinkCloud() {
        new Thread(() -> {
            String note;
            try {
                String cookie = sessionCookie;
                if (cookie == null) cookie = adminLogin();
                if (cookie == null) {
                    note = "Unlink failed: the frame is still starting";
                } else {
                    sessionCookie = cookie;
                    int code = post("http://127.0.0.1:8787/api/cloud/disconnect", "{}", cookie);
                    if (code == 401) sessionCookie = null;
                    note = code == 200 ? "Unlinked from FrameOS Cloud"
                            : "Unlink failed: http " + code;
                }
            } catch (Exception e) {
                note = "Unlink failed: " + e;
            }
            refreshCloudStatus();
            final String message = note;
            runOnUiThread(() -> Toast.makeText(this, message, Toast.LENGTH_LONG).show());
        }, "cloud-unlink").start();
    }

    /**
     * The admin password: frame.json's once the runtime has written it (it is
     * the frame's, and the frame page may have changed it), minted on the first
     * start otherwise, as a Pi's setup script generates one. A constant would be
     * the same password on every frame ever flashed.
     */
    String adminPassword() {
        if (adminPass == null) {
            JSONObject admin = frameConfig().optJSONObject("frameAdminAuth");
            adminPass = admin == null ? "" : admin.optString("pass", "");
            if (adminPass.isEmpty()) adminPass = prefs.getString("adminPass", "");
            if (adminPass.isEmpty() || adminPass.equals(DEFAULT_PASSWORD)) {
                adminPass = randomPassword(8);
                prefs.edit().putString("adminPass", adminPass).apply();
            }
        }
        return adminPass;
    }

    /**
     * The frame's own name, as boot/frame.json keeps it (a Pi has its
     * hostname): the panel's title, and what a plane calls it. Empty until the
     * runtime has written the file.
     */
    String frameName() {
        return frameConfig().optString("name", "").trim();
    }

    /** boot/frame.json as the runtime wrote it; empty when there is none. */
    private JSONObject frameConfig() {
        try {
            File config = new File(getFilesDir(), "boot/frame.json");
            if (!config.isFile()) return new JSONObject();
            return new JSONObject(readText(config));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    /**
     * The QR of a link, drawn by the runtime (utils/qr.nim): a phone scans it
     * and lands on the frame page with the key already in the URL, which is
     * not something to type. Null until the runtime has started.
     */
    Bitmap frameQr(String data) {
        try {
            String cookie = sessionCookie;
            if (cookie == null) {
                cookie = adminLogin();
                if (cookie == null) return null;
                sessionCookie = cookie;
            }
            java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                    new java.net.URL("http://127.0.0.1:8787/api/admin/qr").openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(3000);
            c.setReadTimeout(5000);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("Cookie", cookie);
            c.getOutputStream().write(("{\"data\":\"" + jsonEscape(data) + "\"}")
                    .getBytes("UTF-8"));
            int code = c.getResponseCode();
            if (code != 200) {
                if (code == 401) sessionCookie = null;
                return null;
            }
            try (InputStream in = c.getInputStream()) {
                return BitmapFactory.decodeStream(in);
            }
        } catch (Exception e) {
            Log.w(TAG, "qr failed: " + e);
            return null;
        }
    }

    private static String jsonEscape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /**
     * The admin panel's QR: the runtime mints a one-time token for it, and
     * `/login?t=` signs the phone in and lands on /admin. The link is spent by
     * that first scan and expires in five minutes (auth.nim). Null until the
     * runtime answers.
     */
    Bitmap adminQr() {
        String origin = frameOrigin();
        if (origin.isEmpty()) return null;
        String token = adminLoginToken();
        if (token == null) return null;
        return frameQr(origin + "/login?t=" + token);
    }

    private String adminLoginToken() {
        try {
            String cookie = sessionCookie;
            if (cookie == null) {
                cookie = adminLogin();
                if (cookie == null) return null;
                sessionCookie = cookie;
            }
            java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                    new java.net.URL("http://127.0.0.1:8787/api/admin/login-token").openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(3000);
            c.setReadTimeout(5000);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("Cookie", cookie);
            c.getOutputStream().write("{}".getBytes("UTF-8"));
            int code = c.getResponseCode();
            if (code == 401) sessionCookie = null;
            if (code != 200) return null;
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                byte[] buffer = new byte[2048];
                int read;
                while ((read = in.read(buffer)) > 0) body.write(buffer, 0, read);
                String token = new JSONObject(body.toString("UTF-8")).optString("token", "");
                return token.isEmpty() ? null : token;
            }
        } catch (Exception e) {
            Log.w(TAG, "admin login token failed: " + e);
            return null;
        }
    }

    /**
     * The frame API's key: the runtime mints one at its first start
     * (frame_access_key.nim) and keeps it in frame.json, so this reads rather
     * than mints. Empty until the runtime has started once.
     */
    String frameAccessKey() {
        return frameConfig().optString("frameAccessKey", "");
    }

    /**
     * Eight characters a person can type off the panel: no i/l/o/0/1 (they
     * read as each other), 30 symbols. The frame's login is rate limited and
     * only reachable on the local network, so this is not a shorter secret
     * than the port, it is one that gets used.
     */
    private static final String PASSWORD_ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789";

    private static String randomPassword(int length) {
        SecureRandom random = new SecureRandom();
        StringBuilder text = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            text.append(PASSWORD_ALPHABET.charAt(random.nextInt(PASSWORD_ALPHABET.length())));
        }
        return text.toString();
    }

    private static String readText(File file) throws Exception {
        try (InputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) body.write(buffer, 0, read);
            return body.toString("UTF-8");
        }
    }

    void restartRuntime() {
        new Thread(() -> {
            String note;
            try {
                int code = postFrame("/restart", "{}");
                note = code == 200 ? "Restart FrameOS: ok" : "Restart FrameOS refused: http " + code;
            } catch (Exception e) {
                note = "Restart FrameOS failed: " + e;
            }
            for (int i = 0; i < 20 && runtimeAlive(); i++) sleep(500);
            startRuntime();
            final String message = note;
            runOnUiThread(() -> Toast.makeText(this, message, Toast.LENGTH_SHORT).show());
        }, "frame-action").start();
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

    /**
     * Back hides the panel. As the home screen it does nothing else, and a
     * frame has no other way out; installed as an ordinary app, two presses in
     * a row leave it (and the runtime goes with it).
     */
    @Override public void onBackPressed() {
        if (panel != null && panel.getVisibility() == View.VISIBLE) {
            hidePanel();
            return;
        }
        if (launchedAsHome()) return;
        long now = System.currentTimeMillis();
        if (now - lastBackAt <= BACK_EXIT_MS) {
            finishAndRemoveTask();
            return;
        }
        lastBackAt = now;
        Toast.makeText(this, "Press Back again to leave FrameOS", Toast.LENGTH_SHORT).show();
    }

    /**
     * True when Android started this app as the home screen: the system's
     * intent carries CATEGORY_HOME, a launcher's icon carries LAUNCHER.
     */
    private boolean launchedAsHome() {
        Intent intent = getIntent();
        return intent != null && intent.hasCategory(Intent.CATEGORY_HOME);
    }

    /** The activity is singleTask: a second tap on its icon arrives here. */
    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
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
        if (panel != null && panel.getVisibility() == View.VISIBLE) applyPanelRotation();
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
                // A turn is a new canvas, and the runtime keeps the picture it
                // packed at the old one until something asks for a render: a
                // scene with an hour-long interval showed the old, sideways
                // picture that long (the Moto, 2026-12-03).
                new Thread(() -> {
                    try { postFrame("/reload", "{}"); } catch (Exception ignored) { }
                }, "frame-turn-redraw").start();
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
            c.getOutputStream().write(("{\"username\":\"" + ADMIN_USER + "\",\"password\":\"" + adminPassword() + "\"}")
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
        boolean wasOwner;
        synchronized (ownerLock) {
            wasOwner = owner == this;
            if (wasOwner) owner = null;
        }
        try { unregisterReceiver(timeZoneChanged); } catch (Exception ignored) { }
        if (nightHandler != null) nightHandler.removeCallbacks(nightTask);
        // A retired instance must not stop the runtime the new one runs.
        if (isFinishing() && wasOwner) stopRuntime();
        if (orientation != null) orientation.disable();
        try { if (out != null) out.close(); } catch (Exception ignored) { }
        try { if (server != null) server.close(); } catch (Exception ignored) { }
        try { if (shmServer != null) shmServer.close(); } catch (Exception ignored) { }
        super.onDestroy();
    }
}
