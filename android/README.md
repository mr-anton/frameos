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
  redraw / restart the runtime, Android settings, leave the frame. Four
  fingers on the glass open and close it; a first start opens it once.
- `AndroidManifest.xml` — `HOME` + `LAUNCHER`, `singleTask`, locked to the
  panel's natural orientation, `configChanges` for every configuration that
  must not recreate the activity.
- `build.sh` — builds and signs the APK with the SDK tools (no Gradle). The
  signing key is never in the repository: pass `ANDROID_KEYSTORE` /
  `ANDROID_KEYSTORE_PASS` / `ANDROID_KEY_ALIAS`, or a throwaway key is generated
  beside the sources (`.debug.keystore`, gitignored) and reused, so updates
  install over the last build.

```sh
./build.sh          # → out/app.apk (~20 KB)
```

The runtime, the driver and the emulator stand are described in
`docs/android-frame.md`; the app reads `frame.bin` and dials `@frameos-input`
(see the doc for both formats).
