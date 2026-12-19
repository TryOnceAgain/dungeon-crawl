#!/bin/bash
# v4.75: build the store-channel Android App Bundle (AAB).
#
# Usage:  bash scripts/build-aab.sh
# Output: ~/workspace/your_files/dungeon-crawl/dungeon-crawl-store.aab
#         (+ dungeon-crawl-store.apk from the store build, and a universal
#          APK extracted from the AAB under build-manual/ for smoke tests)
#
# Pipeline: STORE_BUILD=1 ./build.sh (store APK + dex + store manifest)
#   -> aapt2 link --proto-format (proto resources/manifest for bundletool)
#   -> assemble base module zip (manifest/ dex/ res/ resources.pb)
#   -> bundletool build-bundle -> jarsigner sign with debug.keystore
#   -> bundletool validate + build-apks --mode=universal verification.
#
# Signing uses the existing debug.keystore so the bundle is verifiable
# end-to-end. A real store submission needs the owner's developer account
# and a formal upload key — deliberately out of scope here.
set -euo pipefail
cd "$(dirname "$0")/.."
export JAVA_HOME=$HOME/workspace/android-tools/jdk
export PATH=$JAVA_HOME/bin:$HOME/workspace/android-tools/sdk/build-tools/34.0.0:$PATH
export LANG=C.UTF-8 LC_ALL=C.UTF-8
ANDROID_JAR=$HOME/workspace/android-tools/sdk/platforms/android-36/android.jar

BUNDLETOOL_VERSION=1.18.3
BUNDLETOOL_SHA256=a099cfa1543f55593bc2ed16a70a7c67fe54b1747bb7301f37fdfd6d91028e29
BUNDLETOOL_DIR=$HOME/workspace/android-tools/bundletool
BUNDLETOOL_JAR=$BUNDLETOOL_DIR/bundletool-all-$BUNDLETOOL_VERSION.jar
mkdir -p "$BUNDLETOOL_DIR"
if [ ! -f "$BUNDLETOOL_JAR" ]; then
  echo "downloading bundletool $BUNDLETOOL_VERSION from google/bundletool GitHub release"
  curl -fL --max-time 300 -o "$BUNDLETOOL_JAR.tmp" \
    "https://github.com/google/bundletool/releases/download/$BUNDLETOOL_VERSION/bundletool-all-$BUNDLETOOL_VERSION.jar"
  mv "$BUNDLETOOL_JAR.tmp" "$BUNDLETOOL_JAR"
fi
echo "$BUNDLETOOL_SHA256  $BUNDLETOOL_JAR" | sha256sum -c -
java -jar "$BUNDLETOOL_JAR" version

ver() { grep -E "^$1=" VERSION | head -1 | cut -d= -f2; }
VERSION_NAME=$(ver versionName); VERSION_CODE=$(ver versionCode)
MIN_SDK=$(ver minSdk); TARGET_SDK=$(ver targetSdk)

# 1) Store-channel build (also produces build-manual/dex + store manifest).
#    SKIP_STORE_BUILD=1 reuses an existing store build-manual (iteration).
if [ "${SKIP_STORE_BUILD:-0}" = "1" ] && [ -f build-manual/dex/classes.dex ] \
   && [ -f build-manual/AndroidManifest-store.xml ] \
   && [ "$(cat build-manual/channel-stamp.txt 2>/dev/null)" = "store" ] \
   && grep -q 'const val STORE_BUILD = true' \
        build-manual/src/com/chang/dungeoncrawl/BuildChannel.kt; then
  echo "reusing existing store build-manual (SKIP_STORE_BUILD=1)"
else
  STORE_BUILD=1 ./build.sh
fi

# 2) Proto-format link of the same resources + store manifest.
aapt2 link --proto-format -o build-manual/base-proto.apk -I "$ANDROID_JAR" \
  --manifest build-manual/AndroidManifest-store.xml \
  --min-sdk-version "$MIN_SDK" --target-sdk-version "$TARGET_SDK" \
  --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" \
  build-manual/compiled.zip

# 3) Assemble the base module.
rm -rf build-manual/aab && mkdir -p build-manual/aab/base/manifest build-manual/aab/base/dex
(cd build-manual/aab/base && unzip -q ../../base-proto.apk)
mv build-manual/aab/base/AndroidManifest.xml build-manual/aab/base/manifest/AndroidManifest.xml
cp build-manual/dex/classes.dex build-manual/aab/base/dex/classes.dex
rm -f build-manual/aab/base/resources.arsc
(cd build-manual/aab/base && zip -qr ../base.zip .)
echo "base module entries: $(unzip -l build-manual/aab/base.zip | tail -1)"

# 4) Bundle + sign (debug keystore; formal upload key is the owner's step).
java -jar "$BUNDLETOOL_JAR" build-bundle \
  --modules=build-manual/aab/base.zip \
  --output=build-manual/dungeon-crawl-store-unsigned.aab
cp build-manual/dungeon-crawl-store-unsigned.aab build-manual/dungeon-crawl-store.aab
jarsigner -keystore debug.keystore -storepass android -keypass android \
  build-manual/dungeon-crawl-store.aab androiddebugkey
jarsigner -verify build-manual/dungeon-crawl-store.aab

# 5) Validate + universal APK round-trip verification.
java -jar "$BUNDLETOOL_JAR" validate --bundle=build-manual/dungeon-crawl-store.aab
java -jar "$BUNDLETOOL_JAR" build-apks \
  --bundle=build-manual/dungeon-crawl-store.aab \
  --output=build-manual/dungeon-crawl-store.apks --mode=universal \
  --ks=debug.keystore --ks-pass=pass:android \
  --ks-key-alias=androiddebugkey --key-pass=pass:android
(cd build-manual && unzip -oq dungeon-crawl-store.apks universal.apk)
aapt dump badging build-manual/universal.apk > build-manual/universal-badging.txt
grep -E "^package:|^sdkVersion:|^targetSdkVersion:" build-manual/universal-badging.txt
aapt dump permissions build-manual/universal.apk

mkdir -p "$HOME/workspace/your_files/dungeon-crawl"
cp build-manual/dungeon-crawl-store.aab \
   "$HOME/workspace/your_files/dungeon-crawl/dungeon-crawl-store.aab"
echo "AAB deliverable: $HOME/workspace/your_files/dungeon-crawl/dungeon-crawl-store.aab"
ls -l "$HOME/workspace/your_files/dungeon-crawl/dungeon-crawl-store.aab"
sha256sum "$HOME/workspace/your_files/dungeon-crawl/dungeon-crawl-store.aab"
