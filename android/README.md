# FrameOS frame — the Android app

The panel half of a FrameOS frame running on Android: it shows the picture the
runtime publishes in shared memory and sends touches back over a Unix socket.
No WebView, no libraries, one Activity.

- `src/net/frameos/frameview/MainActivity.java` — the app: mmap frame reader,
  3-slot bitmap pipeline, `View` painter that turns the picture by the frame's
  `rotate`, touch → socket, Home-screen behaviour, and an orientation listener
  that saves the device's physical angle through the runtime's frame API.
- `src/net/frameos/frameview/Panel.java` — the panel's own settings over the
  picture: orientation (auto or a fixed turn), brightness, keep-awake, status,
  redraw / restart the runtime, Android settings, leave the frame. A hold in
  the top-left corner opens and closes it; a first start opens it once.
- `AndroidManifest.xml` — `HOME` + `LAUNCHER`, `singleTask`, locked to the
  panel's natural orientation, `configChanges` for every configuration that
  must not recreate the activity.
- `src/net/frameos/frameview/Provision.java` — a new frame from nothing:
  downloads a Linux userland (Ubuntu base armhf, gzip) and the FrameOS release
  (GitHub, armv7), unpacks both with a tar reader of its own, drops this
  frame's driver and the getrandom shim in, writes `boot/frame.json` (panel
  size from the real display, device time zone) and `etc/resolv.conf`, all
  inside `files/`. No root, no adb, and an uninstall takes it all.
- `assets/bin/` — `proot` (Termux, armv7) with its `loader` and two bionic
  libs; `assets/frameos/` — this frame's `frameBuffer.so` and `libshim.so`. The
  app runs the runtime in the rootfs under `files/rootfs` as its own child,
  with no root. `jni/frameosshm.c` is the one native piece: the
  frame's ashmem fd goes to the runtime in `SCM_RIGHTS`, because Android's
  process spawn inherits no fd but 0/1/2.
- `build.sh` — builds and signs the APK with the SDK tools (no Gradle). The
  signing key is never in the repository: pass `ANDROID_KEYSTORE` /
  `ANDROID_KEYSTORE_PASS` / `ANDROID_KEY_ALIAS`, or a throwaway key is generated
  beside the sources (`.debug.keystore`, gitignored) and reused, so updates
  install over the last build. The native half builds with the NDK
  (`$ANDROID_HOME/ndk/*`, armeabi-v7a + arm64) into `lib/` of the APK.

```sh
./build.sh          # → out/app.apk (~150 KB with proot and the native lib)
```

Network: the runtime keeps Android's (it is the app's child — same uid and the
same `inet` group, so its sockets are allowed), but its glibc reads
`/etc/resolv.conf`, which a rootfs tarball does not have: the app writes it into
the rootfs from the device's own DNS servers, and again on every connectivity
change. HTTPS inside the rootfs needs trust anchors, so the app also builds
`etc/ssl/certs/ca-certificates.crt` from `/system/etc/security/cacerts` once. The
panel's **Network** button opens Android's Wi-Fi settings, and its status line
shows the SSID and address.

The runtime, the driver and the stands are described in
`docs/android-frame.md`: the app owns the picture's ashmem region and serves
its fd on `@frameos-shm`, and dials/serves `@frameos-input` for touches (both
formats in the doc).
