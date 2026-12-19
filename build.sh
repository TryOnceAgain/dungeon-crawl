#!/bin/bash
# Manual build pipeline (mirrors cloud-workbench-app; Gradle daemon not used).
# Kotlin is compiled with the embeddable compiler that ships inside the
# local Gradle 8.7 distribution — no network, no external dependencies.
set -e
cd "$(dirname "$0")"
export JAVA_HOME=$HOME/workspace/android-tools/jdk
export PATH=$JAVA_HOME/bin:$HOME/workspace/android-tools/sdk/build-tools/34.0.0:$PATH
export LANG=C.UTF-8 LC_ALL=C.UTF-8
ANDROID_JAR=$HOME/workspace/android-tools/sdk/platforms/android-36/android.jar
GLIB=$HOME/workspace/android-tools/gradle/gradle-8.7/lib
KOTLIN_STDLIB=$GLIB/kotlin-stdlib-1.9.22.jar
KOTLINC_CP="$GLIB/kotlin-compiler-embeddable-1.9.22.jar:$KOTLIN_STDLIB:$GLIB/kotlin-reflect-1.9.22.jar:$GLIB/trove4j-1.0.20200330.jar:$GLIB/annotations-24.0.1.jar"

# Version single source of truth is ./VERSION — edit only there.
ver() { grep -E "^$1=" VERSION | head -1 | cut -d= -f2; }
VERSION_NAME=$(ver versionName)
VERSION_CODE=$(ver versionCode)
MIN_SDK=$(ver minSdk)
TARGET_SDK=$(ver targetSdk)
[ -n "$VERSION_NAME" ] && [ -n "$VERSION_CODE" ] && [ -n "$MIN_SDK" ] && [ -n "$TARGET_SDK" ] \
  || { echo "build.sh: VERSION file incomplete" >&2; exit 1; }
echo "build: versionName=$VERSION_NAME versionCode=$VERSION_CODE minSdk=$MIN_SDK targetSdk=$TARGET_SDK"
# v4.75 dual channel: STORE_BUILD=1 builds the store variant (self-update
# compiled out, offline manifest) as dungeon-crawl-store.apk. Default
# (unset/0) is the direct channel, byte-for-byte the previous behaviour.
STORE_BUILD=${STORE_BUILD:-0}
if [ "$STORE_BUILD" = "1" ]; then CHANNEL=store; OUT_APK=dungeon-crawl-store.apk
else CHANNEL=direct; OUT_APK=dungeon-crawl.apk; fi
echo "build: channel=$CHANNEL out=$OUT_APK"

# Preserve the signing keystore OUTSIDE build-manual (wiped below).
if [ -f build-manual/debug.keystore ] && [ ! -f debug.keystore ]; then
  cp build-manual/debug.keystore debug.keystore
fi
rm -rf build-manual && mkdir -p build-manual/classes build-manual/dex
# Compile from a source copy so the store channel can flip BuildChannel
# without touching the source tree (committed default stays false).
mkdir -p build-manual/src
cp -r app/src/main/java/. build-manual/src/
MANIFEST=app/src/main/AndroidManifest.xml
if [ "$STORE_BUILD" = "1" ]; then
  sed -i 's/const val STORE_BUILD = false/const val STORE_BUILD = true/' \
    build-manual/src/com/chang/dungeoncrawl/BuildChannel.kt
  [ "$(grep -c 'const val STORE_BUILD = true' \
    build-manual/src/com/chang/dungeoncrawl/BuildChannel.kt)" = "1" ] \
    || { echo "build.sh: STORE_BUILD flip failed" >&2; exit 1; }
  python3 scripts/make-store-manifest.py \
    app/src/main/AndroidManifest.xml build-manual/AndroidManifest-store.xml
  MANIFEST=build-manual/AndroidManifest-store.xml
fi
echo "$CHANNEL" > build-manual/channel-stamp.txt
aapt2 compile --dir app/src/main/res -o build-manual/compiled.zip
aapt2 link -o build-manual/app-unsigned.apk -I "$ANDROID_JAR" \
  --manifest "$MANIFEST" \
  --min-sdk-version "$MIN_SDK" --target-sdk-version "$TARGET_SDK" --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" \
  build-manual/compiled.zip

# Kotlin compile (sources live under app/src/main/java, as in the sibling project).
java -cp "$KOTLINC_CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect \
  -cp "$ANDROID_JAR:$KOTLIN_STDLIB" \
  -d build-manual/classes \
  $(find build-manual/src -name "*.kt")

# Dex app classes + kotlin-stdlib (d8 here wants explicit .class files,
# not directory/jar inputs, so the stdlib jar is expanded first).
mkdir -p build-manual/stdlib && (cd build-manual/stdlib && jar xf "$KOTLIN_STDLIB")
d8 --lib "$ANDROID_JAR" --min-api "$MIN_SDK" --output build-manual/dex \
  $(find build-manual/classes build-manual/stdlib -name "*.class" ! -name "module-info.class" ! -path "*META-INF/versions*")
cd build-manual && cp app-unsigned.apk app-with-dex.apk && zip -j app-with-dex.apk dex/classes.dex >/dev/null && cd ..
zipalign -p -f 4 build-manual/app-with-dex.apk build-manual/app-aligned.apk
if [ ! -f debug.keystore ]; then
  keytool -genkeypair -keystore debug.keystore -storepass android -keypass android \
    -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US"
fi
apksigner sign --ks debug.keystore --ks-pass pass:android --key-pass pass:android \
  --out "$OUT_APK" build-manual/app-aligned.apk
apksigner verify --verbose "$OUT_APK"
aapt dump badging "$OUT_APK"
aapt dump permissions "$OUT_APK"
# Canonical deliverable copy (direct keeps its historic name/path).
mkdir -p "$HOME/workspace/your_files/dungeon-crawl"
cp "$OUT_APK" "$HOME/workspace/your_files/dungeon-crawl/$OUT_APK"
echo "deliverable: $HOME/workspace/your_files/dungeon-crawl/$OUT_APK"
