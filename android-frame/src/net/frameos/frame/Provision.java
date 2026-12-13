package net.frameos.frame;

import android.content.Context;
import android.os.Build;
import android.provider.Settings;
import android.net.wifi.WifiManager;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;

/**
 * The one thing a new frame needs: boot/frame.json. The runtime is a native
 * bionic library inside the APK (lib/<abi>/libframeosrt.so, extracted by the
 * installer into nativeLibraryDir), so there is no userland to download, no
 * rootfs, no proot, and nothing to fetch from the network on first start.
 */
final class Provision {
    private static final String TAG = "FrameOS";

    private Provision() {}

    /** True when this frame's config has been written. */
    static boolean ready(File files) {
        return new File(files, "boot/frame.json").isFile();
    }

    /** Writes boot/frame.json: this panel, no control plane yet. */
    static void writeConfig(File files, int width, int height, String timeZone,
                            String adminPassword, String name, String frameHost) throws Exception {
        File boot = new File(files, "boot");
        if (!boot.isDirectory() && !boot.mkdirs()) throw new Exception("no " + boot);
        File assets = new File(files, "assets");
        assets.mkdirs();
        try (FileOutputStream out = new FileOutputStream(new File(boot, "frame.json"))) {
            out.write(frameJson(assets, width, height, timeZone, adminPassword, name, frameHost)
                    .getBytes("UTF-8"));
        }
        Log.i(TAG, "frame.json: " + width + "x" + height);
    }

    static String frameJson(File assets, int width, int height, String timeZone,
                            String adminPassword, String name, String frameHost) {
        return "{\n"
                + "  \"frameHost\": \"" + (frameHost == null || frameHost.isEmpty() ? "127.0.0.1" : frameHost) + "\",\n"
                // What the frame calls itself on its own page and to a plane it
                // is linked to (a Pi has its hostname here).
                + "  \"name\": " + jsonString(name) + ",\n"
                + "  \"framePort\": 8787,\n"
                // The frame's API asks for its own key (frame_access_key.nim):
                // the runtime mints one at its first start and keeps it here.
                + "  \"frameAccess\": \"private\",\n"
                + "  \"width\": " + width + ",\n"
                + "  \"height\": " + height + ",\n"
                + "  \"device\": \"android.frame\",\n"
                + "  \"rotate\": 0,\n"
                + "  \"debug\": false,\n"
                // No control plane on this frame: nothing to send logs to.
                + "  \"serverSendLogs\": false,\n"
                + "  \"timeZone\": \"" + timeZone + "\",\n"
                // Scene snapshots and saved assets: the app's own storage, the
                // only place bionic lets this process write (there is no /srv).
                + "  \"assetsPath\": " + jsonString(assets.getPath()) + ",\n"
                + "  \"frameAdminAuth\": {\"enabled\": true, \"user\": \"admin\", "
                + "\"pass\": " + jsonString(adminPassword) + "}\n"
                + "}\n";
    }

    /**
     * This device's LAN IPv4 address — the address a phone (or a backend)
     * actually reaches it at, whatever name it registered with the router
     * under (on stock Android an unreadable {@code android-<serial>}). Null
     * when no IPv4 is up yet.
     */
    static String lanAddress(Context context) {
        try {
            WifiManager wifi = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
            if (wifi != null && wifi.isWifiEnabled()) {
                int ip = wifi.getConnectionInfo().getIpAddress();
                if (ip != 0) {
                    return (ip & 0xff) + "." + ((ip >> 8) & 0xff) + "." + ((ip >> 16) & 0xff)
                            + "." + ((ip >> 24) & 0xff);
                }
            }
        } catch (Exception ignored) {
        }
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /**
     * `frameHost` is this device's current LAN address, rewritten at every
     * app start before the runtime reads the file — a DHCP change or a
     * network move is picked up at the next launch, and links the runtime
     * hands out (the control QR) always name the address the frame is on
     * now. A host handed in from the admin is overwritten by the next
     * launch: the address is a fact of the network, not a setting.
     * Provisioning writes 127.0.0.1 here only until this runs (it runs in
     * the same start); with no address up yet the file keeps what it had.
     */
    static String syncHost(File files, String host) throws Exception {
        File config = new File(files, "boot/frame.json");
        if (!config.isFile()) return host;
        org.json.JSONObject json = new org.json.JSONObject(readText(config));
        String current = json.optString("frameHost", "").trim();
        if (host == null || host.trim().isEmpty()) return current;
        if (current.equals(host)) return host;
        json.put("frameHost", host);
        writeJson(config, json);
        Log.i(TAG, "frame.json: host " + host);
        return host;
    }

    private static String jsonString(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    /**
     * The name a new frame introduces itself by: Android's own device name —
     * the owner may have called the frame anything, in any script — else the
     * model. Written at provisioning only, so a name given on the frame or by
     * a plane afterwards is never overwritten by this app.
     */
    static String deviceName(Context context) {
        String name = Build.VERSION.SDK_INT >= 25
                ? Settings.Global.getString(context.getContentResolver(), Settings.Global.DEVICE_NAME)
                : null;
        if (name == null || name.trim().isEmpty()) name = Build.MODEL;
        // One line of JSON: a control character would break the file, and a cut
        // between the halves of a surrogate pair would break the name.
        String text = (name == null ? "" : name).replaceAll("\\p{Cntrl}", "").trim();
        if (text.codePointCount(0, text.length()) > 64) {
            text = text.substring(0, text.offsetByCodePoints(0, 64));
        }
        return text.isEmpty() ? "Frame" : text;
    }

    /**
     * A frame provisioned by the first version of this app answered on
     * `frameAccess: "public"` and logged in with the same password on every
     * frame. Rewritten once, before the runtime starts (it mints the API key
     * then), and never touched again: the runtime is otherwise the only writer
     * of this file. A password the owner has changed is left alone.
     */
    static void upgradeConfig(File files, String password) throws Exception {
        File config = new File(files, "boot/frame.json");
        if (!config.isFile()) return;
        org.json.JSONObject json = new org.json.JSONObject(readText(config));
        boolean changed = false;
        if ("public".equals(json.optString("frameAccess", ""))) {
            json.put("frameAccess", "private");
            changed = true;
        }
        org.json.JSONObject admin = json.optJSONObject("frameAdminAuth");
        if (admin != null) {
            String pass = admin.optString("pass", "");
            if (pass.isEmpty() || pass.equals(MainActivity.DEFAULT_PASSWORD)) {
                admin.put("pass", password);
                changed = true;
            }
        }
        if (!changed) return;
        writeJson(config, json);
        Log.i(TAG, "frame.json: private access, own password");
    }

    /** True when boot/scenes.json is the frame's own first scene, not a plane's. */
    static boolean isHintScene(File files) {
        File scenes = new File(files, "boot/scenes.json");
        if (!scenes.isFile()) return false;
        try {
            return readText(scenes).contains("\"frameos-android-hint\"");
        } catch (Exception e) {
            return false;
        }
    }

    /** True for what this app or the image put there, never for a name a person chose. */
    static boolean placeholderName(String name) {
        return name.isEmpty() || name.equals("127.0.0.1") || name.equals("localhost")
                || name.equals("0.0.0.0") || name.equals("FrameOS frame")
                || name.equals("FrameOS Setup");
    }

    /**
     * The frame's name follows the Android device's until a person gives the
     * frame a name of its own (its page, a plane): from then on that name is
     * the frame's and the device's no longer reaches it. `lastSynced` is what
     * this app wrote there last, kept in its own storage; the return value is
     * what to keep for the next start. Run before the runtime starts, which is
     * the only time this app may write frame.json.
     */
    static String syncName(File files, String androidName, String lastSynced) throws Exception {
        File config = new File(files, "boot/frame.json");
        if (!config.isFile()) return lastSynced;
        org.json.JSONObject json = new org.json.JSONObject(readText(config));
        String current = json.optString("name", "").trim();
        if (current.equals(androidName)) return androidName;
        if (!current.equals(lastSynced) && !placeholderName(current)) return lastSynced;
        if (current.equals(androidName)) return androidName;
        json.put("name", androidName);
        writeJson(config, json);
        Log.i(TAG, "frame.json: name " + androidName);
        return androidName;
    }

    /**
     * The frame's zone follows the device's by the same rule as its name: until
     * a person sets a zone on the frame, whose page then owns it (an Android
     * frame cannot set the device's own zone: that call is a system permission
     * no ordinary app may hold).
     */
    static String syncTimeZone(File files, String deviceZone, String lastSynced) throws Exception {
        File config = new File(files, "boot/frame.json");
        if (!config.isFile() || deviceZone.isEmpty()) return lastSynced;
        org.json.JSONObject json = new org.json.JSONObject(readText(config));
        String current = json.optString("timeZone", "").trim();
        if (current.equals(deviceZone)) return deviceZone;
        if (!follows(current, lastSynced)) return lastSynced;
        json.put("timeZone", deviceZone);
        writeJson(config, json);
        Log.i(TAG, "frame.json: time zone " + deviceZone);
        return deviceZone;
    }

    /**
     * The canvas matches the panel: the frame.json width/height are the
     * window's own size, and a device that has changed which side is up (a
     * phone this app now opens portrait, 2026-12-03) would otherwise draw a
     * landscape picture into a portrait window with black bars. Only while no
     * plane manages the frame: a linked frame's size is its plane's.
     */
    static boolean syncSize(File files, int width, int height) throws Exception {
        File config = new File(files, "boot/frame.json");
        if (!config.isFile() || width <= 0 || height <= 0) return false;
        org.json.JSONObject json = new org.json.JSONObject(readText(config));
        if (json.optString("serverHost", "").length() > 0) return false;
        int w = json.optInt("width", 0), h = json.optInt("height", 0);
        if (w <= 0 || h <= 0) return false;
        // The side up is what matters, not the pixels: a frame's resolution is
        // its own setting (frame.json width/height, the frame page's), and the
        // app only makes sure that setting stands the way the panel does. A
        // foldable's window changes size as it folds, and rewriting the canvas
        // for that would re-render the frame on every fold.
        if ((w > h) == (width > height)) return false;
        json.put("width", width);
        json.put("height", height);
        json.put("rotate", 0);
        writeJson(config, json);
        Log.i(TAG, "frame.json: canvas " + width + "x" + height);
        return true;
    }

    /** frame.json's zone, "" when it has none yet. */
    static String timeZone(File files) throws Exception {
        File config = new File(files, "boot/frame.json");
        if (!config.isFile()) return "";
        return new org.json.JSONObject(readText(config)).optString("timeZone", "").trim();
    }

    /**
     * Whether frame.json's value is still this app's to change: it wrote the
     * one there last time, or nobody ever set one. Anything else is a person's.
     */
    static boolean follows(String current, String lastSynced) {
        return current.isEmpty() || current.equals(lastSynced);
    }

    private static void writeJson(File config, org.json.JSONObject json) throws Exception {
        File temp = new File(config.getPath() + ".new");
        try (FileOutputStream out = new FileOutputStream(temp)) {
            out.write(json.toString(2).getBytes("UTF-8"));
        }
        if (!temp.renameTo(config)) throw new Exception("cannot replace " + config);
    }

    private static String readText(File file) throws Exception {
        java.io.ByteArrayOutputStream body = new java.io.ByteArrayOutputStream();
        try (java.io.InputStream in = new java.io.FileInputStream(file)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) body.write(buffer, 0, read);
        }
        return body.toString("UTF-8");
    }
}
