# The Android frame

An Android device (`android/`) as a FrameOS **frame**, not a client: the
runtime draws on it the way it draws on a Pi or an ESP32, and the app is its
panel and its glass. There is no WebView, no HTTP in the frame path, and no
port of the engine.

```
FrameOS runtime (the release binary, arm64, inside a Debian rootfs)
  └─ drivers/androidFrame.so   (frameos/src/drivers/androidFrame)
        ├─ reportPanelCanvas(RGB565, rotates) → the runtime keeps one 565
        │                                       canvas and hands it the scene
        ├─ render(image)             → copies it into a slot of the app's
        │                              ashmem region (the fd comes over a socket)
        └─ input thread              → dials the app's abstract socket and
                                       sends DriverInputEvents to the host
                                              ↓
android/ (the app)
        ├─ owns the region, maps it, paints the newest slot (3 slots, never
        │  overwrite one that is drawn or waiting)
        ├─ touches → "d/m/u x y" lines on the socket
        ├─ is the HOME screen: starts on boot, Home never leaves it
        └─ on a physical turn saves `rotate` through the runtime's frame API
```

## The transport

The picture lives in an **ashmem region the app owns**, mapped by both
processes: the app allocates and maps it read-only, the runtime maps the same
pages as its frame buffer. Nothing about a frame touches the flash.

```
u32 'ARMF', width, height, stride, slotSeq, frames, rotate,
    panelWidth << 16 | panelHeight
then two RGB565 slots of width * height * 2 bytes
```

`slotSeq` is `seq << 1 | slot`, published after the pixels and the geometry are
in memory (a release store), so a reader that sees the new word reads a whole
picture. `width`/`height` are the scene as the runtime drew it (the panel's
dims, swapped at 90/270), `rotate` is the turn the app applies while drawing,
and the panel word is fixed (`1280 << 16 | 800` in the stand). The region is
sized once, for the panel: a rotation swaps width and height, so a slot still
fits and the size never has to change (a mapping that shrinks under a reader is
a `SIGBUS`).

**The fd travels, not a path.** A process Android spawns inherits no fd but
0/1/2 — `java.lang.Process` closes the rest — so the app hands the region over
on an abstract socket of its own (`@frameos-shm`): the driver connects, writes
`F\n`, and reads back the size as text with the fd attached in `SCM_RIGHTS`
(`android/jni/frameosshm.c` is the one native piece, 40 lines; the driver's
`requestShm` is the other side). Reopening `/proc/<pid>/fd/<n>` is not an
option: on this kernel it opens a fresh, empty ashmem region (`mmap` fails with
`EINVAL`).

`$FRAMEOS_ANDROID_DIR/frame.bin` remains as the fallback for a stand with no
app, or an app that could not make a region: same layout, one memory-mapped
file the driver creates (`0666`), never resized downward. The emulator stand
runs that way.

The app owns the touch socket — an **abstract** one (`@frameos-input`), so there
is no file and no SELinux file label the runtime would have to be allowed to
connect to (a `shell_data_file` socket is refused to an Android app:
`avc: denied … tclass=sock_file`). The driver dials it and reconnects when the
app restarts; input is `d x y` / `m x y` / `u x y` / `c` in panel pixels, turned
into `dikPointerDown` / `dikPointerAbs` / `dikPointerUp` / `dikPointerCancel`
with the wire scale of `docs/events-contract.json`.

## The driver

`frameos/src/drivers/androidFrame/androidFrame.nim`, registered as the
`androidFrame` driver in `backend/app/drivers/drivers.py` and mapped from the
device name `android.frame` in `backend/app/drivers/devices.py`. It is a
driver module like any other (the codegen writes `frameos_driver_*` exports), so
it builds as a shared library with
`frameos/tools/build_driver_libraries.py` and as part of a runtime built for
this device.

- **No evdev**: the app is the input device, and there is no `/dev/input` to
  read. That is why `drivers_for_frame("android.frame")` returns the driver
  alone.
- **Rotation is the panel's**: the driver reports `rotates = true` (from
  `render`, where the host polls it — a `threadvar` written at init is not what
  the render thread reads), so `drivers.render` hands it the scene as drawn and
  the runtime keeps one RGB565 canvas across rotations. The app draws the
  picture turned by the header's `rotate`; the driver only publishes it. A
  touch arrives in panel pixels, which is what the runtime's
  `panelToScenePoint` expects.
- **No framebuffer, no `/dev`**: nothing here opens a device node.

## The app

`android/` — one Activity, no libraries, ~550 lines, built with the SDK tools
(`android/build.sh`; no Gradle, no signing key in the repository).

- the newest frame is copied into a free bitmap and painted by a plain `View`
  (not a `SurfaceView`: its layer is not caught by `screencap` and it sits
  behind an opaque window on the emulator tested);
- a frame leaves the queue only once it reached the screen;
- `HOME` + `LAUNCHER`, `singleTask`, `configChanges` for every configuration
  that must not recreate the activity;
- immersive flags include the `LAYOUT_*` ones so the picture's area never
  shrinks while a system bar shows.

### A fixed panel, the turn in the picture

The activity is locked to the display's natural orientation
(`screenOrientation="landscape"`), so the window is always the panel
(1280×800) and never resizes. The device's physical angle comes from an
`OrientationEventListener` (the accelerometer; it works while the activity is
locked), snapped to 0/90/180/270 and debounced by 200 ms. The listener counts
the device's turn counter-clockwise while frame.json's `rotate` and
`Canvas.rotate` count clockwise, so the snapped angle is inverted
(`(360 - angle) % 360`) before it is saved. A turn saves
`rotate` through the runtime's own frame API (`POST /api/frames/<id>`,
`{"rotate": 90}`) with the reused admin session: the runtime writes
`frame.json` atomically and reloads itself. The app never writes that file —
the runtime's writer is the only one, which also keeps the two from racing.

The runtime then renders the scene at the turned size (`800×1280` at 90/270)
into its kept RGB565 canvas; the driver copies it and the app turns it when it
draws (`canvas.rotate`), which the GPU does for free. The picture exactly fills
the panel after the turn — no scaling, no letterbox — and the display's own
rotation animation never runs. A reload costs ~15 ms on the stand (a heavy
scene can take a few hundred ms to rebuild); the old picture is shown until the
new one arrives.

Touch is even simpler: the window is the panel, so `MotionEvent.getX/Y` is
already a panel pixel. The app sends it as is, and the runtime's
`pointerToScenePoint` turns it into the scene's pixel with the same `rotate`
(`180` included). No inverse transform in the app or the driver.

The app's `requestedRotate` is written before the save and cleared on failure;
a failed save (the runtime may still be starting) is retried with a backoff
from 3 s up to 60 s while the physical angle stays put, and again once the
first frame appears (the fixed angle's first save usually beats the runtime).
`width`/`height` in `frame.json` stay the panel's, so the driver's panel hint is
true for the life of the process and the runtime never falls back to an RGBA
canvas.

### The runtime: a proot child, no root

The app runs the runtime itself — `proot` (the Termux build, armv7) in
`assets/bin/` with its `loader` and two bionic libs, ~200 KB — over the Debian
rootfs in the app's files (`files/rootfs`, provisioned once). No root, no
chroot, no `su`:

```
proot -r <files>/rootfs -b /dev -b /proc -b /sys -w / /usr/bin/env
  PATH=/usr/bin:/bin LD_PRELOAD=/opt/frameos/libshim.so
  FRAMEOS_ANDROID_DIR=/tmp FRAMEOS_CONFIG=/boot/frame.json …
  /opt/frameos/frameos
```

- `PROOT_LOADER`, `LD_LIBRARY_PATH` and `PROOT_TMP_DIR` point into the app's
  files; `PROOT_NO_SECCOMP=1` is required: proot's ptrace accelerator hits an
  assertion (`IS_IN_SYSENTER`) on this 3.10 kernel and dies mid-run.
- **Exactly one runtime.** `Process.destroy()` reaches proot, our own child; the
  runtime is proot's child and survives it, so a restart could leave an orphan
  drawing into the same ashmem region — two pictures mixed on the panel (seen
  2026-11-24). Before every start and in the watchdog the app scans `/proc` for
  processes whose command line *starts with* `/opt/frameos/frameos` (same uid,
  so it may signal them) and kills them; the watchdog also restarts when the
  count is not one. It has to be the leading word: proot's own command line
  carries the runtime path as its last argument, and matching that turned the
  watchdog into a restart loop.
- The runtime is the app's own child, so nothing else may start one: the
  watchdog is a `Process` (`exitValue` while running), its RSS comes from
  `/proc/<pid>/statm`, and a wedged render loop is caught by its output going
  silent. That output is **logcat**, tag `FrameOS`: a ring buffer in RAM that
  rotates itself, because a log file would sit on the flash and a tmpfs needs
  the root this variant does not have. The app drains the child's stdout, logs
  it and counts the bytes for the watchdog.
- `chroot` and the app's storage both need no privileges here, and the frame
  fd needs no path: the two processes share only the ashmem region.
- **Network is the app's**: the runtime is its child, so it has the app's uid and
  its `inet` group and Android lets its sockets out. What it does not have is a
  resolver file: a rootfs tarball carries no `/etc/resolv.conf`, and the CA
  anchors a Debian bundle expects live in Android's per-app `cacerts`. The app
  writes both into the rootfs on start and on every connectivity change
  (`resolv.conf` from `LinkProperties.getDnsServers()`, the bundle as one
  concatenation of `/system/etc/security/cacerts/*`), and the panel's Network
  button opens Android's Wi-Fi settings with the SSID and address on its status
  line. A helper started by `su` instead of by the app has **no** `inet` group
  and no network at all — that is a stand-only trap, not a runtime one.
- Cost on a Cortex-A7: proot added ~16% CPU while rendering at ~10 fps; the
  runtime's own render was unchanged.

### A new frame, from an APK and a network

Provisioning is the app's, in `android/src/net/frameos/frameview/Provision.java`:
on first start, when `files/rootfs/opt/frameos/frameos` is missing, it

1. downloads a minimal armhf userland (`ubuntu-base-…-armhf.tar.gz`, gzip — Java
   cannot read the `.xz` Debian publishes) and unpacks it into `files/rootfs`
   with its own tar reader (ustar/GNU/PAX names, symlinks, hardlinks, modes;
   device nodes are skipped, proot brings this frame's `/dev`);
2. downloads the FrameOS release for armv7 from GitHub and takes the one file
   inside it (`…/frameos`) as `rootfs/opt/frameos/frameos`;
3. copies this frame's driver (`assets/frameos/frameBuffer.so`) and the
   getrandom shim (`libshim.so`) into the rootfs, proot and its libraries into
   `files/bin`;
4. writes `boot/frame.json` — panel size from `getRealSize` (the window metrics
   leave the status bar out and gave a 1280×752 scene), the device's time zone,
   `device: "framebuffer"` and the prototype admin pair — and the network files
   of the section below.

The downloads are kept in `files/download`, so a run interrupted after one of
them does not fetch it again; a half-unpacked rootfs is removed and redone from
the top. A frame with no scenes then shows the built-in `system/index` ("No
scenes installed yet", its address to open) — that is the first-run state, not
a failure. Everything lives under the app's storage, so `pm uninstall` leaves
nothing behind.

### Nothing of our own for the cloud or the scenes

A frame with no scenes is a normal first state: the runtime falls back to its
built-in `system/index` (frame URL, address, network, link state), and the cloud
link is the runtime's own device flow (`cloud/device_flow.nim`: a user code and
a QR drawn on the panel, started from the frame's portal page or the admin
`POST /api/cloud/connect`) or a claim code typed on the portal
(`claimToken`). The app adds **no** pairing screen and no link button of its
own: it only gives the runtime its network, and the panel keeps the one
shortcut that needs a keyboard Android provides — Wi-Fi settings.

### The panel's own settings

A one-finger hold of ~0.9 s in the top-left corner (`ADMIN_CORNER = 140` px)
opens a settings sheet over the picture; the same hold closes it, and so does
Done. The upstream four-finger tap does not work on the DPF103's `gslX680`:
the panel sees three fingers, and after any multi-finger gesture the controller
stops reporting until a reboot. Once the hold opens the sheet the app sends the
runtime a cancel, so a scene never acts on a hand meant for the panel. On a first start (no saved rotation) the sheet comes up on its own, so
the way the frame hangs is chosen before a picture is there.

The sheet holds what only the Android side knows: orientation (Auto, the
accelerometer as before, or a fixed `rotate` for a frame hung on its side),
brightness and keep-awake, a status line (scene size, rotate, fps, input, age
of the last frame), Redraw and Restart FrameOS through the runtime's frame
API on localhost, Android settings, and Leave the frame (Settings > Home:
the app is the home screen, so this is the way out). It is all kept in the
app's `SharedPreferences`; a fixed rotation is also saved as frame.json's
`rotate`, because the runtime renders the scene at the turned size. The app
is the only writer of `rotate` on Android: the runtime's frame page is not
reachable here, and its value would fight the chosen angle.

## On a control plane

The frame is a normal local-rendering frame: the plane pushes scenes and
settings, the runtime draws them on the device. Do **not** turn "Render scenes"
on for it (`render_mode: remote`), or the plane renders and the device only
shows pictures — the opposite of what this is for.

## Running it on an emulator

An Android 7 (API 24) arm64 tablet with 1 GB RAM is the closest thing to the
frames this targets. The runtime runs from an extracted Debian rootfs, with the
driver built against this tree:

```sh
# 1. the driver, cross-built for arm64 (the runtime-build image has nim 2.2,
#    aarch64-linux-gnu-gcc and python3 for the codegen; the tree's own nim.cfg
#    points arm64 at aarch64-elf-gcc, so name the pair explicitly)
docker run --rm --platform linux/amd64 \
  -v "$PWD/frameos:/src:ro" -v "$PWD/frame-stand:/stand:ro" \
  -v "$PWD/frame-stand/out:/out" frameos-runtime-build bash -c '
  export PATH=/opt/nim-2.2.4/bin:$PATH
  cp -a /src /tmp/repo && cd /tmp/repo/frameos
  python3 tools/generate_driver_sources.py --config /stand/frame-android.json
  nim c --app:lib --noMain --mm:orc -d:release -d:frameosDriverLibrary \
    --cpu:arm64 --os:linux \
    --arm64.linux.gcc.exe:aarch64-linux-gnu-gcc \
    --arm64.linux.gcc.linkerexe:aarch64-linux-gnu-gcc \
    --path:src --path:. --path:pixie/src \
    --out:/out/androidFrame.so src/drivers/shared/androidFrame.nim'
```

The rest of the stand is the release rootfs: Debian bookworm arm64, the
`frameos-<version>-debian-bookworm-arm64` tarball, `libssl.so.1.1` (the
release binary is built against OpenSSL 1.1; the runtime built from this tree
uses the rootfs's OpenSSL 3), `ca-certificates` and a `resolv.conf`. On the
device: `chroot`, start the runtime with `FRAMEOS_ANDROID_DIR=/ao`, then start
the app; it maps `frame.bin` and binds the socket. Run the emulator with
`-gpu host`: `-gpu swiftshader_indirect` can lose the host window's
`DisplaySurfaceGl` on a rotation and show a grey window, while the guest
framebuffer (`screencap`) stays correct.

`frame.json` on that stand: `device: "android.frame"`, `width`/`height` equal to
the screen, `frameHost: "0.0.0.0"` (so a control plane reaches the frame's admin
page), an admin password, and an `eventMap` for edge swipes if the frame should
change scenes from the screen:

```json
{"eventMap": [
  {"event": "edgeSwipe", "match": {"edge": "bottom"}, "emit": "sceneSwitcher", "as": {}},
  {"event": "edgeSwipe", "match": {"edge": "top"},    "emit": "sceneSettings", "as": {}}
]}
```

## Known limits

- The runtime's rootfs has to be provisioned once (`files/rootfs`: a Debian
  armhf tree with `opt/frameos` and its `libshim.so`); the app only extracts
  proot's own pieces from its assets. `frame.bin` under
  `$FRAMEOS_ANDROID_DIR` is still the fallback when no region is handed over
  (the emulator stand).
- The frame API save (`POST /api/frames/<id>`) needs the admin session until a
  driver-origin path exists; the app keeps it and re-logs in on a 401. The
  runtime writes `frame.json` atomically as root: the app is not allowed to
  create a file in the boot directory under SELinux.
- The admin password is a constant in the prototype app; a product build
  generates it and shows it to the owner.
- The panel's settings live in the app, not in the runtime: a fixed rotation
  overrides what a control plane writes to `rotate` on the next start (Auto
  leaves it alone), and Wi-Fi is Android's — the chroot has no
  NetworkManager or wpa_supplicant, so the runtime's Wi-Fi page does nothing
  here. The panel sheet links to Android's own settings instead.
- The emulator (run it with `-gpu host`) and Block Drop's 0.03 s interval give
  about 32 fps in the app; the driver's copy is 0.1–1 ms. Before the panel
  hint was reported from `render` (where the host polls it), the runtime fell
  back to an RGBA canvas and the driver packed every pixel — the app showed
  2 fps. With `-gpu swiftshader_indirect` the emulator window can lose its
  `DisplaySurfaceGl` and go grey while the guest framebuffer is still fine.

## Tests

`backend/app/drivers/tests/test_devices.py` pins the device → driver mapping
(the driver alone, no evdev). The module compiles as a library on every commit
that touches it; there is no Android CI job yet.
