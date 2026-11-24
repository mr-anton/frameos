package net.frameos.frameview;

import android.content.res.AssetManager;
import android.system.Os;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.zip.GZIPInputStream;

/**
 * Everything a brand-new frame needs, fetched and built by the app itself: no
 * root, no adb, no image to flash. The two large pieces come from the network
 * (a Linux userland and the FrameOS runtime), the small ones travel in the APK
 * (proot and its libraries, this frame's driver, the getrandom shim).
 *
 * <p>Everything lands under the app's own storage, so uninstalling the app
 * takes the whole frame with it.
 */
final class Provision {
    private static final String TAG = "FrameOS";

    // The userland the runtime lives in: a minimal armhf Linux, gzip so Java
    // can read it (Debian ships .xz, which it cannot).
    static final String ROOTFS_URL =
            "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/"
            + "ubuntu-base-24.04.3-base-armhf.tar.gz";
    // The runtime itself: the same release the stand runs, built for armv7.
    static final String RUNTIME_URL =
            "https://github.com/FrameOS/frameos/releases/download/v2026.11.14/"
            + "frameos-2026.11.14-debian-trixie-armhf.tar.gz";

    interface Progress {
        void at(String stage);
    }

    private Provision() {}

    /** True when files/rootfs holds a runtime, i.e. nothing has to be fetched. */
    static boolean ready(File files) {
        return new File(files, "rootfs/opt/frameos/frameos").isFile();
    }

    /**
     * Gets the frame from "an APK and a network" to "a runtime that can start".
     * Steps are idempotent: a half-done run is redone from the top, which is
     * cheaper to reason about than resuming into a rootfs of unknown shape.
     */
    static void run(File files, AssetManager assets, Progress progress) throws Exception {
        File rootfs = new File(files, "rootfs");
        File cache = new File(files, "download");
        File opt = new File(rootfs, "opt/frameos");
        File bin = new File(files, "bin");
        if (!cache.isDirectory() && !cache.mkdirs()) throw new Exception("no " + cache);

        progress.at("userland");
        File userland = new File(cache, "rootfs.tar.gz");
        download(ROOTFS_URL, userland, progress);
        Log.i(TAG, "provision: extracting the userland");
        deleteTree(rootfs);
        if (!rootfs.mkdirs()) throw new Exception("no " + rootfs);
        untar(new FileInputStream(userland), rootfs, null);
        userland.delete();

        progress.at("runtime");
        File release = new File(cache, "frameos.tar.gz");
        download(RUNTIME_URL, release, progress);
        Log.i(TAG, "provision: extracting the runtime");
        if (!opt.isDirectory() && !opt.mkdirs()) throw new Exception("no " + opt);
        final File target = new File(opt, "frameos");
        // A release tarball is a build directory; only one file inside matters.
        untar(new FileInputStream(release), rootfs, name ->
                name.endsWith("/frameos") && !name.contains("/vendor/") ? target : null);
        release.delete();
        if (!target.isFile()) throw new Exception("no runtime in the release tarball");
        Os.chmod(target.getPath(), 0755);

        progress.at("driver");
        File drivers = new File(opt, "drivers");
        if (!drivers.isDirectory() && !drivers.mkdirs()) throw new Exception("no " + drivers);
        copyAsset(assets, "frameos/frameBuffer.so", new File(drivers, "frameBuffer.so"));
        copyAsset(assets, "frameos/libshim.so", new File(opt, "libshim.so"));
        File boot = new File(rootfs, "boot");
        if (!boot.isDirectory() && !boot.mkdirs()) throw new Exception("no " + boot);

        progress.at("proot");
        if (!bin.isDirectory() && !bin.mkdirs()) throw new Exception("no " + bin);
        for (String name : new String[]{"proot", "loader", "libtalloc.so.2", "libandroid-shmem.so"}) {
            File file = new File(bin, name);
            copyAsset(assets, "bin/" + name, file);
            Os.chmod(file.getPath(), 0755);
        }
        progress.at("");
        Log.i(TAG, "provision: done");
    }

    /** Frames JSON the runtime starts from: this panel, no control plane yet. */
    static String frameJson(int width, int height, String timeZone) {
        return "{\n"
                + "  \"frameHost\": \"127.0.0.1\",\n"
                + "  \"framePort\": 8787,\n"
                + "  \"frameAccess\": \"public\",\n"
                + "  \"width\": " + width + ",\n"
                + "  \"height\": " + height + ",\n"
                + "  \"device\": \"framebuffer\",\n"
                + "  \"rotate\": 0,\n"
                + "  \"debug\": false,\n"
                + "  \"timeZone\": \"" + timeZone + "\",\n"
                + "  \"frameAdminAuth\": {\"enabled\": true, \"user\": \"admin\", "
                + "\"pass\": \"frameos\"}\n"
                + "}\n";
    }

    // ------------------------------------------------------------- the pieces

    private static void download(String url, File target, Progress progress) throws Exception {
        if (target.isFile() && target.length() > 0) return;   // a kept download
        HttpURLConnection connection = null;
        for (int hop = 0; hop < 5; hop++) {
            connection = (HttpURLConnection) new URL(url).openConnection();
            connection.setConnectTimeout(20000);
            connection.setReadTimeout(60000);
            connection.setInstanceFollowRedirects(false);
            int code = connection.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                url = connection.getHeaderField("Location");
                connection.disconnect();
                continue;
            }
            if (code != 200) throw new Exception("http " + code + " for " + url);
            break;
        }
        if (connection == null) throw new Exception("no answer for " + url);
        long total = connection.getContentLength();
        long seen = 0;
        long last = 0;
        try (InputStream in = connection.getInputStream();
             OutputStream out = new FileOutputStream(target)) {
            byte[] buffer = new byte[64 * 1024];
            int got;
            while ((got = in.read(buffer)) > 0) {
                out.write(buffer, 0, got);
                seen += got;
                if (seen - last > 4 * 1024 * 1024) {   // a line every 4 MB
                    last = seen;
                    progress.at(total > 0 ? (100 * seen / total) + "%" : seen / 1048576 + " MB");
                }
            }
        } finally {
            connection.disconnect();
        }
        Log.i(TAG, "provision: " + target.getName() + " " + seen / 1048576 + " MB");
    }

    private static void copyAsset(AssetManager assets, String name, File target) throws Exception {
        try (InputStream in = assets.open(name);
             OutputStream out = new FileOutputStream(target)) {
            byte[] buffer = new byte[8192];
            int got;
            while ((got = in.read(buffer)) > 0) out.write(buffer, 0, got);
        }
    }

    /**
     * A tar reader (ustar, GNU or PAX names) over a gzip stream. `only` picks
     * the entries to unpack into a file of its choosing — nil unpacks
     * everything under `dest` as the archive says.
     */
    private static void untar(InputStream raw, File dest, Only only) throws Exception {
        InputStream in = new GZIPInputStream(raw, 64 * 1024);
        byte[] header = new byte[512];
        String longName = null;
        String paxPath = null;
        while (true) {
            if (!readFully(in, header)) return;
            if (isZeroBlock(header)) return;
            String name = string(header, 0, 100);
            if (longName != null) {
                name = longName;
                longName = null;
            }
            if (paxPath != null) {
                name = paxPath;
                paxPath = null;
            }
            String prefix = string(header, 345, 155);
            if (prefix.length() > 0 && !name.startsWith("/")) name = prefix + "/" + name;
            long size = octal(header, 124, 12);
            char type = (char) (header[156] & 0xff);
            String link = string(header, 157, 100);
            int mode = (int) octal(header, 100, 8);

            if (type == 'x' || type == 'g') {
                byte[] payload = new byte[(int) size];
                if (!readFully(in, payload)) return;
                skipPadding(in, size);
                String record = new String(payload, "UTF-8");
                for (String line : record.split("\n")) {
                    int eq = line.indexOf('=');
                    if (eq <= 0) continue;
                    String key = line.substring(0, eq).trim();
                    if (key.isEmpty()) continue;   // the "<len> " prefix
                    if (key.equals("path")) paxPath = line.substring(eq + 1);
                }
                continue;
            }
            if (type == 'L' || type == 'K') {   // GNU long name / long link
                byte[] payload = new byte[(int) size];
                if (!readFully(in, payload)) return;
                skipPadding(in, size);
                String text = new String(payload, "UTF-8");
                int nul = text.indexOf('\0');
                text = nul >= 0 ? text.substring(0, nul) : text;
                if (type == 'L') longName = text; else link = text;
                continue;
            }

            File target = only == null ? safeChild(dest, name) : only.targetFor(name);
            if (type == '5') {
                // A tarball read for one file (`only`) leaves its other
                // directories alone: the release ships a build tree that has no
                // business inside the rootfs.
                if (only == null && target != null && !target.isDirectory()
                        && !target.mkdirs()) {
                    Log.w(TAG, "provision: mkdir " + target);
                }
                skipPadding(in, size);
                continue;
            }
            if (type == '2') {   // symlink
                if (target != null) {
                    target.getParentFile().mkdirs();
                    target.delete();
                    try {
                        Os.symlink(link, target.getPath());
                    } catch (Exception e) {
                        Log.w(TAG, "provision: symlink " + name + ": " + e);
                    }
                }
                skipPadding(in, size);
                continue;
            }
            if (type == '1') {   // hardlink to something already unpacked
                if (target != null && only == null) {
                    File from = safeChild(dest, link);
                    target.getParentFile().mkdirs();
                    target.delete();
                    try {
                        if (from != null) Os.link(from.getPath(), target.getPath());
                    } catch (Exception e) {
                        Log.w(TAG, "provision: link " + name + ": " + e);
                    }
                }
                skipPadding(in, size);
                continue;
            }
            if (type != '0' && type != 0 && type != '7') {
                // A device node or fifo: this frame's /dev comes from proot.
                skipPadding(in, size);
                continue;
            }
            if (target == null) {
                skip(in, size);
                skipPadding(in, size);
                continue;
            }
            target.getParentFile().mkdirs();
            long left = size;
            try (OutputStream out = new FileOutputStream(target)) {
                byte[] buffer = new byte[64 * 1024];
                while (left > 0) {
                    int want = (int) Math.min(buffer.length, left);
                    int got = in.read(buffer, 0, want);
                    if (got <= 0) return;
                    out.write(buffer, 0, got);
                    left -= got;
                }
            }
            if (type != '7') Os.chmod(target.getPath(), mode & 0777);
            skipPadding(in, size);
        }
    }

    interface Only {
        /** The file this entry must become, or nil to skip its bytes. */
        File targetFor(String name);
    }

    private static File safeChild(File root, String name) {
        if (name.startsWith("/") || name.contains("..")) return null;
        name = name.replace("../", "").replace("./", "");
        if (name.endsWith("/")) name = name.substring(0, name.length() - 1);
        return name.isEmpty() ? null : new File(root, name);
    }

    private static boolean readFully(InputStream in, byte[] buffer) throws Exception {
        int off = 0;
        while (off < buffer.length) {
            int got = in.read(buffer, off, buffer.length - off);
            if (got < 0) return false;
            off += got;
        }
        return true;
    }

    private static void skip(InputStream in, long bytes) throws Exception {
        byte[] buffer = new byte[8192];
        while (bytes > 0) {
            int got = in.read(buffer, 0, (int) Math.min(buffer.length, bytes));
            if (got < 0) throw new Exception("truncated archive");
            bytes -= got;
        }
    }

    private static void skipPadding(InputStream in, long size) throws Exception {
        long pad = (512 - size % 512) % 512;
        if (pad > 0) skip(in, pad);
    }

    private static boolean isZeroBlock(byte[] block) {
        for (byte b : block) if (b != 0) return false;
        return true;
    }

    private static String string(byte[] block, int offset, int length) {
        int end = offset;
        while (end < offset + length && block[end] != 0) end++;
        return new String(block, offset, end - offset);
    }

    private static long octal(byte[] block, int offset, int length) {
        long value = 0;
        for (int i = offset; i < offset + length; i++) {
            int c = block[i] & 0xff;
            if (c < '0' || c > '7') continue;
            value = value * 8 + (c - '0');
        }
        return value;
    }

    static void deleteTree(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteTree(child);
        file.delete();
    }
}
