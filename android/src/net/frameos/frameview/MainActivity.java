package net.frameos.frameview;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.Network;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.net.LocalSocketAddress;
import android.os.Bundle;
import android.os.MemoryFile;
import android.provider.Settings;
import android.system.Os;
import android.util.Log;
import android.view.MotionEvent;
import android.view.OrientationEventListener;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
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

    private Frame view;
    private volatile OutputStream out;
    // The bound socket behind `server`: LocalServerSocket borrows its fd and
    // LocalSocket closes it when collected, which killed this app's input
    // socket with EBADF once the local went out of scope.
    private LocalSocket inputSocket;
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
    // This panel's controller (gslX680) stops reporting after multi-finger
    // gestures (upstream's four-finger tap also never fires: it sees three),
    // so the panel opens on a one-finger hold in the top-left corner.
    private static final int ADMIN_CORNER = 140;      // px on either axis
    private static final long ADMIN_HOLD_MS = 900;
    private SharedPreferences prefs;
    private int storedRotate = AUTO;
    private Panel panel;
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
    private final BroadcastReceiver networkReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            syncNetwork();
        }
    };
    // A wedged render loop keeps the process and its memory, and stops writing
    // to chroot.log. Every cycle writes there, and even a scene sleeping an
    // hour writes its line before the sleep, so silence is the signal.
    private static final long STALL_MS = 180000;
    private long lastLogSize = -1;
    private long lastLogChangeMs;
    private volatile long runtimeBytes;   // what the runtime has said so far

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
        openFrameMemory();
        syncNetwork();
        registerReceiver(networkReceiver,
                new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION));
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
        if (storedRotate >= 0) {
            // A fixed angle is the truth from the first moment: no sensor, and
            // no wait for one to settle. The save retries until the runtime is up.
            deviceRotate = storedRotate;
            requestRotate(storedRotate);
        }
        if (firstRun) showPanel();
    }

    /**
     * The runtime is this app's own child: no root, no chroot. proot (the
     * Termux build, in `assets/`) gives it the Debian rootfs in the app's
     * files, and the frame's ashmem fd comes in as an env value, so the two
     * processes share the picture and nothing else.
     */
    private void startRuntime() {
        synchronized (lock) {
            if (startPending || provisioning) return;
            startPending = true;
        }
        new Thread(() -> {
            try {
                stopRuntime();
                File rootfs = new File(getFilesDir(), "rootfs");
                File bin = new File(getFilesDir(), "bin");
                if (!Provision.ready(getFilesDir())) {
                    // A new frame: the userland, the runtime and this frame's
                    // driver arrive here, into the app's own storage. No root,
                    // no adb, nothing left outside the app when it is removed.
                    provisioning = true;
                    try {
                        Provision.run(getFilesDir(), getAssets(), stage -> {
                            provisionStatus = stage;
                            if (!stage.isEmpty()) Log.i(TAG, "provision: " + stage);
                        });
                        syncNetwork();   // a fresh rootfs has no resolv.conf
                        provisionStatus = "";
                    } catch (Exception e) {
                        Log.e(TAG, "provision failed: " + e);
                        provisionStatus = "failed: " + e;
                        // A half-downloaded archive or half-unpacked rootfs
                        // would be taken for a finished one next time: start
                        // the next attempt from nothing.
                        Provision.deleteTree(new File(getFilesDir(), "download"));
                        Provision.deleteTree(rootfs);
                        return;
                    } finally {
                        provisioning = false;
                    }
                }
                // The runtime refuses to boot without it, and a frame that was
                // never configured (or lost its file) still has to come up.
                File config = new File(rootfs, "boot/frame.json");
                if (!config.isFile()) {
                    config.getParentFile().mkdirs();
                    try (java.io.FileOutputStream out = new java.io.FileOutputStream(config)) {
                        out.write(Provision.frameJson(panelWidth(), panelHeight(),
                                java.util.TimeZone.getDefault().getID()).getBytes("UTF-8"));
                    }
                    Log.i(TAG, "frame.json: " + panelWidth() + "x" + panelHeight());
                }
                if (!extractTools(bin)) return;
                ProcessBuilder pb = new ProcessBuilder(
                        new File(bin, "proot").getPath(),
                        "-r", rootfs.getPath(),
                        "-b", "/dev", "-b", "/proc", "-b", "/sys",
                        "-w", "/", "/usr/bin/env",
                        "PATH=/usr/bin:/bin",
                        "LD_PRELOAD=/opt/frameos/libshim.so",
                        "FRAMEOS_ANDROID_DIR=/tmp",
                        "FRAMEOS_CONFIG=/boot/frame.json",
                        "FRAMEOS_SCENES_JSON=/boot/scenes.json",
                        "/opt/frameos/frameos");
                // proot's own pieces: its bionic libs, its loader, and a temp
                // dir it can write (it names no path of the guest's).
                pb.environment().put("LD_LIBRARY_PATH", bin.getPath());
                pb.environment().put("PROOT_TMP_DIR", getFilesDir().getPath());
                pb.environment().put("PROOT_LOADER", new File(bin, "loader").getPath());
                // proot's ptrace accelerator trips on this kernel (3.10):
                pb.environment().put("PROOT_NO_SECCOMP", "1");
                pb.redirectErrorStream(true);
                Process started = pb.start();
                runtime = started;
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
                Log.i(RUNTIME_TAG, line.length() > 2000 ? line.substring(0, 2000) : line);
            }
        } catch (Exception e) {
            Log.w(TAG, "runtime output: " + e);
        }
    }

    private boolean runtimeAlive() {
        return alive(runtime);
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
     * The proot build and its two libs travel in the APK: about 200 KB, and a
     * frame that has them never needs the network or root to run its runtime.
     */
    private boolean extractTools(File bin) {
        String[] names = {"proot", "loader", "libtalloc.so.2", "libandroid-shmem.so"};
        if (!bin.isDirectory() && !bin.mkdirs()) return false;
        for (String name : names) {
            File target = new File(bin, name);
            try {
                if (target.length() == getAssets().open("bin/" + name).available()) continue;
            } catch (Exception e) {
                Log.e(TAG, "asset bin/" + name + ": " + e);
                return false;
            }
            try (InputStream from = getAssets().open("bin/" + name);
                 OutputStream to = new java.io.FileOutputStream(target)) {
                byte[] buffer = new byte[8192];
                int got;
                while ((got = from.read(buffer)) > 0) to.write(buffer, 0, got);
                target.setExecutable(true);
            } catch (Exception e) {
                Log.e(TAG, "extract bin/" + name + ": " + e);
                return false;
            }
        }
        return true;
    }

    private void stopRuntime() {
        Process p = runtime;
        if (p != null) {
            p.destroy();
            runtime = null;
        }
        // destroy() reaches proot, our own child; the runtime is proot's child
        // and survives it — a second one then draws into the same region and
        // the picture shows both (seen 2026-11-24). Same uid: we may kill it.
        killRuntimes();
    }

    /** Every process of ours whose path is the runtime, ours to kill or not. */
    private void killRuntimes() {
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
            // proot's own command line carries the runtime path as its last
            // argument: only a process that STARTS with it is the runtime.
            if (command == null || !command.startsWith("/opt/frameos/frameos")) continue;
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
        File[] entries = new File("/proc").listFiles();
        if (entries == null) return 0;
        for (File entry : entries) {
            try {
                Integer.parseInt(entry.getName());
            } catch (NumberFormatException notAPid) {
                continue;
            }
            String command = readSmallFile(new File(entry, "cmdline"));
            if (command != null && command.startsWith("/opt/frameos/frameos")) count++;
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
                // A runtime proot outlived (or two of them) is not something to
                // reason about: keep exactly one.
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
            } else if (nowMs - lastLogChangeMs > STALL_MS) {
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

    // ---------------------------------------------------------- the network

    /**
     * The runtime keeps Android's network (it is this process's child, same
     * uid, same sockets), but its glibc reads /etc/resolv.conf, which a rootfs
     * tarball does not carry — on the stand it was a `nameserver` typed in by
     * hand. Written here from the device's own DNS servers, again whenever the
     * network changes, so a frame that joins another Wi-Fi keeps resolving.
     */
    private void syncNetwork() {
        try {
            File etc = new File(getFilesDir(), "rootfs/etc");
            if (!etc.isDirectory() && !etc.mkdirs()) return;
            ConnectivityManager cm =
                    (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            Network network = cm.getActiveNetwork();
            LinkProperties properties = network == null ? null : cm.getLinkProperties(network);
            if (properties == null) return;   // offline: keep what is there
            StringBuilder resolv = new StringBuilder();
            for (InetAddress dns : properties.getDnsServers()) {
                resolv.append("nameserver ").append(dns.getHostAddress()).append('\n');
            }
            if (resolv.length() == 0) return;
            try (java.io.FileOutputStream out =
                         new java.io.FileOutputStream(new File(etc, "resolv.conf"))) {
                out.write(resolv.toString().getBytes("UTF-8"));
            }
            syncCertificates(new File(etc, "ssl/certs"));
            Log.i(TAG, "resolv.conf: " + resolv.toString().trim().replace('\n', ' '));
        } catch (Exception e) {
            Log.w(TAG, "network config: " + e);
        }
    }

    /**
     * HTTPS inside the rootfs needs trust anchors: Android keeps them per-app
     * as hashed files, and a Debian-style bundle is one concatenation of them.
     * Made once (the list changes only with a system update).
     */
    private void syncCertificates(File dir) {
        File bundle = new File(dir, "ca-certificates.crt");
        if (bundle.length() > 0) return;
        File[] certs = new File("/system/etc/security/cacerts").listFiles();
        if (certs == null || certs.length == 0) return;
        if (!dir.isDirectory() && !dir.mkdirs()) return;
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(bundle)) {
            byte[] buffer = new byte[8192];
            for (File cert : certs) {
                try (InputStream in = new java.io.FileInputStream(cert)) {
                    int got;
                    while ((got = in.read(buffer)) > 0) out.write(buffer, 0, got);
                }
                out.write('\n');
            }
            Log.i(TAG, "ca-certificates.crt from " + certs.length + " anchors");
        } catch (Exception e) {
            Log.w(TAG, "ca bundle: " + e);
        }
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
        // pixels either way.
        int bytes = HEADER_WORDS * 4 + SHM_SLOTS * width * height * 2;
        frameBytes = bytes;
        try {
            frameMemory = new MemoryFile("frameos-frame", bytes);
            FileDescriptor fd = (FileDescriptor) MemoryFile.class
                    .getMethod("getFileDescriptor").invoke(frameMemory);
            // A number this app picks, above anything the framework hands out
            // here: dup2 gives it and leaves it off the close-on-exec list, which
            // is what lets `su` and the runtime inherit it.
            frameFd = 300;
            while (new File("/proc/self/fd/" + frameFd).exists()) frameFd++;
            Os.dup2(fd, frameFd);
            frameMap = new FileInputStream(fd).getChannel()
                    .map(FileChannel.MapMode.READ_ONLY, 0, bytes);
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
        LocalServerSocket server;
        try {
            server = new LocalServerSocket(SHM_SOCKET);
        } catch (Exception e) {
            Log.w(TAG, "no shm socket: " + e);
            return;
        }
        while (running) {
            try (LocalSocket peer = server.accept()) {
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
            return map;
        } catch (Exception e) {
            Log.w(TAG, "map failed: " + e);
            return null;
        }
    }

    /** The stand's fallback: a runtime with no region passed writes a file. */
    private ByteBuffer mapFrameFile(int headerBytes) throws Exception {
        File file = new File(DIR, "frame.bin");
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
            if (event.getPointerCount() != 1 || event.getX() >= ADMIN_CORNER
                    || event.getY() >= ADMIN_CORNER) return false;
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

    /**
     * The panel's own size, before any turn: what frame.json has to say. The
     * real display, not the window — metrics leave out the status bar (752 of
     * the 800 on a frame that shows one) and the scene would be a strip.
     */
    private int panelWidth() {
        return Math.max(1, realSize().x);
    }

    private int panelHeight() {
        return Math.max(1, realSize().y);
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
        try {
            unregisterReceiver(networkReceiver);
        } catch (Exception e) {
            Log.w(TAG, "receiver: " + e);
        }
        running = false;
        if (isFinishing()) stopRuntime();
        if (orientation != null) orientation.disable();
        try { if (out != null) out.close(); } catch (Exception ignored) { }
        try { if (server != null) server.close(); } catch (Exception ignored) { }
        super.onDestroy();
    }
}
