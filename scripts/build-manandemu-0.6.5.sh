#!/bin/bash
# ManandEmu 0.6.5 manual low-memory build: gba-ds native (CMake) + NDS host/core
# + javac/d8/aapt2. Exists because the Gradle daemon dies in this VM
# ("Could not receive a message from the daemon", RAM ~0.5 GiB available).
# Prerequisite: deps/ fetched and libmgba built, as scripts/build-android.sh
# does before its Gradle step (mGBA + SDL2 clones, libmgba.a per ABI).
set -euo pipefail
cd "$(dirname "$0")/.."
ROOT="$PWD"
export JAVA_HOME="${JAVA_HOME:-$HOME/workspace/proactivity/apk-demo/tools/jdk-17.0.21.1+2}"
export PATH="$JAVA_HOME/bin:$PATH"
ANDROID_HOME="${ANDROID_HOME:-$HOME/workspace/android-sdk}"
NDK="${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/26.1.10909125}"
BT="$ANDROID_HOME/build-tools/34.0.0"
AJ="$ANDROID_HOME/platforms/android-34/android.jar"
OUT="$ROOT/build/manandemu-manual"
NATIVE="$OUT/native"
rm -rf "$OUT/classes" "$OUT/dex"
mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/lib/arm64-v8a" "$OUT/gen"

[ -f deps/mgba/build-android-arm64-v8a/libmgba.a ] || {
  echo "deps/libmgba missing: run scripts/build-android.sh once (it fetches deps and builds libmgba before Gradle)" >&2; exit 1; }

echo "== native (libmain + libSDL2 + libmanandemu_host)"
cmake -S android/app/src/main/cpp -B "$NATIVE" \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26 \
  -DANDROID_STL=c++_static -DCMAKE_BUILD_TYPE=Release \
  -DGBADS_SDL_SRC="$ROOT/deps/SDL2" -DGBADS_MGBA_SRC="$ROOT/deps/mgba" \
  -DGBADS_MGBA_BUILD_ROOT="$ROOT/deps/mgba" -DGBADS_VERSION="$(cat VERSION)" >/dev/null
cmake --build "$NATIVE" -j2 >/dev/null
STRIP="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"
for lib in "$NATIVE/libmain.so" "$NATIVE/SDL/libSDL2.so" "$NATIVE/libmanandemu_host.so"; do
  cp "$lib" "$OUT/lib/arm64-v8a/"; "$STRIP" "$OUT/lib/arm64-v8a/$(basename "$lib")"
done
cp android/app/src/main/jniLibs/arm64-v8a/melondsds_libretro_android.so "$OUT/lib/arm64-v8a/"

echo "== mlkit (bundled offline Japanese OCR)"
mkdir -p "$OUT/mlkit" "$OUT/assets"
cp -r android/app/src/main/assets/. "$OUT/assets/"
for aar in third_party/mlkit/*.aar; do
  name="$(basename "$aar" .aar)"
  mkdir -p "$OUT/mlkit/$name"
  (cd "$OUT/mlkit/$name" && unzip -oq "$ROOT/$aar" 'classes.jar' 'assets/*' 'jni/arm64-v8a/*' 2>/dev/null || true)
  [ -d "$OUT/mlkit/$name/assets" ] && cp -r "$OUT/mlkit/$name/assets/." "$OUT/assets/"
  [ -d "$OUT/mlkit/$name/jni/arm64-v8a" ] && cp "$OUT/mlkit/$name"/jni/arm64-v8a/*.so "$OUT/lib/arm64-v8a/" 2>/dev/null || true
done

echo "== resources"
"$BT/aapt2" compile --dir android/app/src/main/res -o "$OUT/res.zip"
sed 's|<manifest |<manifest package="id.manandemu.app" |' \
  android/app/src/main/AndroidManifest.xml > "$OUT/AndroidManifest.xml"
"$BT/aapt2" link -o "$OUT/unsigned.apk" -I "$AJ" \
  --manifest "$OUT/AndroidManifest.xml" \
  -A "$OUT/assets" \
  --java "$OUT/gen" --custom-package io.github.kyannon.gbads \
  "$OUT/res.zip" \
  --min-sdk-version 26 --target-sdk-version 34 \
  -0 .tflite -0 .fb -0 .binarypb -0 .pb \
  --version-code 11 --version-name 0.6.5

echo "== java"
mkdir -p "$OUT/gen/io/github/kyannon/gbads"
cat > "$OUT/gen/io/github/kyannon/gbads/BuildConfig.java" <<'EOF'
package io.github.kyannon.gbads;
public final class BuildConfig {
    public static final boolean DEBUG = true;
    public static final String APPLICATION_ID = "id.manandemu.app";
    public static final String VERSION_NAME = "0.6.5";
    public static final int VERSION_CODE = 11;
}
EOF
find deps/SDL2/android-project/app/src/main/java android/app/src/main/java "$OUT/gen" \
  -name '*.java' > "$OUT/sources.txt"
"$JAVA_HOME/bin/javac" -encoding UTF-8 -source 17 -target 17 -cp "$AJ" \
  -d "$OUT/classes" @"$OUT/sources.txt"

echo "== dex"
find "$OUT/classes" -name '*.class' > "$OUT/classes.txt"
find "$OUT/mlkit" -name 'classes.jar' >> "$OUT/classes.txt"
ls third_party/mlkit/*.jar >> "$OUT/classes.txt" 2>/dev/null || true
"$BT/d8" --lib "$AJ" --min-api 26 --output "$OUT/dex" @"$OUT/classes.txt"

echo "== pack + align + sign"
python3 - "$OUT" <<'PYEOF'
import sys, zipfile, os
out = sys.argv[1]
with zipfile.ZipFile(os.path.join(out, "unsigned.apk"), "a", zipfile.ZIP_STORED) as z:
    for name in sorted(os.listdir(os.path.join(out, "dex"))):
        if name.endswith(".dex"):
            z.write(os.path.join(out, "dex", name), name)
    libdir = os.path.join(out, "lib/arm64-v8a")
    for name in sorted(os.listdir(libdir)):
        z.write(os.path.join(libdir, name), "lib/arm64-v8a/" + name)
PYEOF
"$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
if [ ! -f "$OUT/debug.keystore" ]; then
  "$JAVA_HOME/bin/keytool" -genkeypair -keystore "$OUT/debug.keystore" \
    -storepass android -keypass android -alias androiddebugkey \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=ManandEmu Debug,O=ManandEmu,C=ID" >/dev/null 2>&1
fi
mkdir -p dist
APK="dist/ManandEmu-0.6.5-debug.apk"
"$BT/apksigner" sign --ks "$OUT/debug.keystore" --ks-pass pass:android \
  --key-pass pass:android --out "$APK" "$OUT/aligned.apk"
"$BT/apksigner" verify "$APK"
echo "OK: $APK"; ls -lh "$APK"
