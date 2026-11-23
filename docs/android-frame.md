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
        ├─ render(image)             → copies it into a slot of frame.bin
        └─ input thread              → dials the app's abstract socket and
                                       sends DriverInputEvents to the host
                                              ↓
android/ (the app)
        ├─ maps frame.bin, paints the newest slot (3 slots, never overwrite one
        │  that is drawn or waiting)
        ├─ touches → "d/m/u x y" lines on the socket
        ├─ is the HOME screen: starts on boot, Home never leaves it
        └─ on a physical turn saves `rotate` through the runtime's frame API
```

## The transport

`frame.bin` (`$FRAMEOS_ANDROID_DIR`, default `/tmp/frameos-android`):

```
u32 'ARMF', width, height, stride, slotSeq, frames, rotate,
    panelWidth << 16 | panelHeight
then two RGB565 slots of width * height * 2 bytes
```

`slotSeq` is `seq << 1 | slot`, published after the pixels and the geometry are
in memory (a release store), so a reader that sees the new word reads a whole
picture. `width`/`height` are the scene as the runtime drew it (the panel's
dims, swapped at 90/270), `rotate` is the turn the app applies while drawing,
and the panel word is fixed (`1280 << 16 | 800` in the stand). The file never
shrinks: a shorter file under a live mapping is a `SIGBUS` in the app, so a
panel can only grow. A rotation swaps width and height and needs no new file —
a slot still fits.

The file is shared memory, not storage: on the Android frame the app mounts a
16 MB tmpfs (`context=u:object_r:shell_data_file:s0`) over the directory before
it starts the runtime, so a frame never reaches the eMMC through the page
cache. Every process on that ROM has its own mount namespace, so the mount and
the runtime are both made with `su -mns <app pid>` — a plain `su` shell's mount
is invisible to the app — and the driver creates the file `0666` (`fchmod`: the
umask under `su` is 077). The runtime's log sits beside the rootfs
(`/data/local/tmp/rootfs/chroot.log`), outside the tmpfs.

The app owns the socket — an **abstract** one (`@frameos-input`), so there is no
file and no SELinux file label the runtime would have to be allowed to connect
to (a `shell_data_file` socket is refused to an Android app:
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
`frame.json` atomically as root and reloads itself. The app cannot create a
file in the boot directory — SELinux refuses `untrusted_app` an `add_name`
there — and the runtime's writer is the one that already exists.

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
from 3 s up to 60 s while the physical angle stays put, and again once
`frame.bin` appears (the fixed angle's first save usually beats the runtime).
`width`/`height` in `frame.json` stay the panel's, so the driver's panel hint is
true for the life of the process and the runtime never falls back to an RGBA
canvas.

### The panel's own settings

A four-finger tap — four fingers down, still, all up within 1.5 s — opens a
settings sheet over the picture; the same gesture closes it, and so does
Done. Once the fourth finger lands the app sends the runtime a cancel and
eats the rest of the gesture, so a scene never acts on a hand meant for the
panel. On a first start (no saved rotation) the sheet comes up on its own, so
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

- The app's frame directory is a constant (`/data/local/tmp/rootfs/ao`) in the
  prototype; a product build uses the app's own storage, where an app and the
  runtime share a uid (proot), and the abstract socket needs no privileges
  either way.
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
