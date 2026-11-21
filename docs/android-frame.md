# The Android frame

An Android device (`android/`) as a FrameOS **frame**, not a client: the
runtime draws on it the way it draws on a Pi or an ESP32, and the app is its
panel and its glass. There is no WebView, no HTTP in the frame path, and no
port of the engine.

```
FrameOS runtime (the release binary, arm64, inside a Debian rootfs)
  └─ drivers/androidFrame.so   (frameos/src/drivers/androidFrame)
        ├─ reportPanelCanvas(RGB565) → the runtime keeps one 565 canvas and
        │                              draws every frame straight into it
        ├─ render(image)             → copies it into a slot of frame.bin
        └─ input thread              → dials the app's abstract socket and
                                       sends DriverInputEvents to the host
                                              ↓
android/ (the app)
        ├─ maps frame.bin, paints the newest slot (3 slots, never overwrite one
        │  that is drawn or waiting)
        ├─ touches → "d/m/u x y" lines on the socket
        ├─ is the HOME screen: starts on boot, Home never leaves it
        └─ on a display size change rewrites frame.json and reloads the runtime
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
picture. The file never shrinks: a shorter file under a live mapping is a
`SIGBUS` in the app, so a panel can only grow. A rotation swaps width and
height and needs no new file — a slot still fits.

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
- **Rotation is the host's**: the driver reports `rotates = false`, so
  `drivers.render` turns the image for a frame with `rotate` set, and the
  driver only publishes the result (and the degrees, for the app's own
  knowledge). A touch then arrives in panel space, which is what the runtime's
  `panelToScenePoint` expects.
- **No framebuffer, no `/dev`**: nothing here opens a device node.

## The app

`android/` — one Activity, no libraries, ~700 lines, built with the SDK tools
(`android/build.sh`; no Gradle, no signing key in the repository).

- the newest frame is copied into a free bitmap and painted by a plain `View`
  (not a `SurfaceView`: its layer is not caught by `screencap` and it sits
  behind an opaque window on the emulator tested);
- a frame leaves the queue only once it reached the screen, and a resize
  repaints the last one (a rotation must not leave a black screen while a
  static scene publishes nothing);
- `HOME` + `LAUNCHER`, `singleTask`, `configChanges` for every configuration
  that must not recreate the activity;
- immersive flags include the `LAYOUT_*` ones so the picture's area never
  shrinks while a system bar shows.

### Panel size = screen size

A frame is mounted once. On a display size change the app rewrites `width` /
`height` in `frame.json` and sends `reload` (with an admin session; the frame's
login route is rate limited, so the session is reused). The runtime re-reads the
config and re-renders at the new size — about 10–30 ms, no process restart. The
picture then matches the view exactly; nothing is scaled or letterboxed.

`reload` is a device command whose origins are `schedule`, `http:admin` and
`system` today, which is why the app needs an admin session for it. Adding
`driver` to that list in `docs/events-contract.json` would let the driver ask
for it over the same socket and remove HTTP from the path entirely.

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
# 1. the driver, cross-built for arm64 (a container with nim 2.2 and
#    aarch64-linux-gnu-gcc; the tree's own nim.cfg points arm64 at
#    aarch64-elf-gcc, so name the pair explicitly)
docker run --rm -v "$PWD:/src:ro" frameos-nim-cross bash -c '
  export PATH=/opt/nim-2.2.4/bin:$PATH
  cd /src/frameos
  python3 tools/generate_driver_sources.py --config /config/frame-android.json
  nim c --app:lib --noMain --mm:orc -d:release -d:frameosDriverLibrary \
    --cpu:arm64 --os:linux \
    --arm64.linux.gcc.exe:aarch64-linux-gnu-gcc \
    --arm64.linux.gcc.linkerexe:aarch64-linux-gnu-gcc \
    --path:/src/frameos/src --path:/src/frameos --path:/src/frameos/pixie/src \
    --out:/tmp/androidFrame.so src/drivers/shared/androidFrame.nim'

# 2. the rootfs: Debian bookworm arm64 + the release tarball for
#    debian-bookworm-arm64 + libssl.so.1.1 (the release binary is built against
#    OpenSSL 1.1) + ca-certificates + a resolv.conf
# 3. on the device: chroot, start, and let the app map the file
```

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
- `reload` needs a session until the contract change above lands; the app keeps
  it and re-logs in on a 401.
- The admin password is a constant in the prototype app; a product build
  generates it and shows it to the owner.
- The emulator's software renderer shows about 50 fps at 1280×800 while the
  runtime publishes about 100: the transport is not the ceiling (a render's
  copy costs ~0.1 ms).

## Tests

`backend/app/drivers/tests/test_devices.py` pins the device → driver mapping
(the driver alone, no evdev). The module compiles as a library on every commit
that touches it; there is no Android CI job yet.
