#!/bin/bash
# Builds and signs the APK with the SDK tools (no Gradle: one Activity, no
# resources, no dependencies). The signing key is never in the repository:
# pass ANDROID_KEYSTORE (+ ANDROID_KEYSTORE_PASS / ANDROID_KEY_ALIAS), or a
# throwaway key is generated in out/ for a local build.
set -e
cd "$(dirname "$0")"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
BT=$(ls -d "$SDK"/build-tools/* | sort -V | tail -1)
JAR="$SDK/platforms/android-24/android.jar"

# Beside the sources, not in out/: the build clears out/ and a fresh key every
# time makes every update INSTALL_FAILED_UPDATE_INCOMPATIBLE.
KEYSTORE="${ANDROID_KEYSTORE:-$PWD/.debug.keystore}"
KEYPASS="${ANDROID_KEYSTORE_PASS:-android}"
ALIAS="${ANDROID_KEY_ALIAS:-androiddebugkey}"

rm -rf out && mkdir -p out/classes
"$BT/aapt2" link -o out/app-unsigned.apk -I "$JAR" --manifest AndroidManifest.xml \
  -A assets --min-sdk-version 21 --target-sdk-version 24
javac --release 8 -classpath "$JAR" -d out/classes src/net/frameos/frameview/*.java
"$BT/d8" --lib "$JAR" --min-api 21 --output out out/classes/net/frameos/frameview/*.class

# The one native piece: passing the frame's fd to the runtime (jni/).
CLANG=$(ls -d "$SDK"/ndk/*/toolchains/llvm/prebuilt/darwin-*/bin | sort -V | tail -1)
for abi in armeabi-v7a:armv7a-linux-androideabi aarch64:aarch64-linux-android; do
  dir="${abi%%:*}"; triple="${abi##*:}"
  mkdir -p "out/lib/$dir"
  "$CLANG/${triple}21-clang" -shared -fPIC -O2 -o "out/lib/$dir/libframeosshm.so" jni/frameosshm.c
done

cd out
zip -q app-unsigned.apk classes.dex
zip -qr app-unsigned.apk lib

if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -keystore "$KEYSTORE" -storepass "$KEYPASS" -keypass "$KEYPASS" \
    -alias "$ALIAS" -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=FrameOS" >/dev/null 2>&1
fi
"$BT/zipalign" -f 4 app-unsigned.apk app-aligned.apk
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass "pass:$KEYPASS" --key-pass "pass:$KEYPASS" \
  --out app.apk app-aligned.apk 2>/dev/null || \
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass "pass:$KEYPASS" --key-pass "pass:$KEYPASS" \
  --out app.apk app-aligned.apk

# Leave only the signed APK: everything else is a build step.
cd ..
rm -rf out/classes out/classes.dex out/app-unsigned.apk out/app-aligned.apk out/app.apk.idsig
ls -lh out/app.apk
