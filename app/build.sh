#!/bin/bash
# Mesh Messenger release build: no Gradle, no external dependencies.
# aapt2 -> javac -> R8 (shrink + obfuscate) -> zipalign -> apksigner
# Signing key is NEVER generated or stored in this tree. Set:
#   KEYSTORE=/path/outside/repo/release.keystore
#   KEY_ALIAS=...  STORE_PASSWORD=...  KEY_PASSWORD=...
# Passwords go to apksigner by environment, never on the command line.
# `./build.sh --unsigned` builds obfuscated APK without signing
# (compile check only; not a release).
set -euo pipefail
cd "$(dirname "$0")"
if [ -f ~/Android/env.sh ]; then source ~/Android/env.sh; fi
ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
BT="$ANDROID_HOME/build-tools/35.0.0"
ANDROID_JAR="$ANDROID_HOME/platforms/android-35/android.jar"
R8_JAR="${R8_JAR:-$HOME/workspace/tools/r8.jar}"
OUT=build
VERSION_NAME=$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' app/src/main/AndroidManifest.xml | head -1)
VERSION_CODE=$(sed -n 's/.*android:versionCode="\([^"]*\)".*/\1/p' app/src/main/AndroidManifest.xml | head -1)
[ -n "$VERSION_NAME" ] && [ -n "$VERSION_CODE" ] || { echo "version not found in manifest" >&2; exit 1; }
[ -f "$R8_JAR" ] || { echo "R8 jar not found at $R8_JAR (set R8_JAR); refusing unobfuscated release" >&2; exit 1; }
rm -rf "$OUT"; mkdir -p "$OUT/res" "$OUT/gen" "$OUT/classes" "$OUT/dex"
"$BT/aapt2" compile --dir app/src/main/res -o "$OUT/res.zip"
"$BT/aapt2" link -o "$OUT/unsigned.apk" -I "$ANDROID_JAR" --manifest app/src/main/AndroidManifest.xml --java "$OUT/gen" --min-sdk-version 26 --target-sdk-version 34 --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" "$OUT/res.zip"
find app/src/main/java "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
javac -source 17 -target 17 -encoding UTF-8 -cp "$ANDROID_JAR" -d "$OUT/classes" @"$OUT/sources.txt"
(cd "$OUT/classes" && jar cf ../classes.jar .)
java -cp "$R8_JAR" com.android.tools.r8.R8 --release --min-api 26 --lib "$ANDROID_JAR" --pg-conf proguard-rules.pro --output "$OUT/dex" "$OUT/classes.jar"
cd "$OUT/dex" && zip -q ../unsigned.apk classes.dex && cd ../..
"$BT/zipalign" -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
if [ "${1:-}" = "--unsigned" ]; then
  cp "$OUT/aligned.apk" "MeshMessenger-v$VERSION_NAME-unsigned.apk"
  echo "Unsigned obfuscated build: MeshMessenger-v$VERSION_NAME-unsigned.apk"; exit 0
fi
: "${KEYSTORE:?set KEYSTORE to the release keystore outside this tree}"
: "${KEY_ALIAS:?set KEY_ALIAS}"; : "${STORE_PASSWORD:?set STORE_PASSWORD}"; : "${KEY_PASSWORD:?set KEY_PASSWORD}"
case "$(readlink -f "$KEYSTORE")" in "$(pwd)"/*) echo "keystore must live outside the repo tree" >&2; exit 1;; esac
export STORE_PASSWORD KEY_PASSWORD
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-key-alias "$KEY_ALIAS" --ks-pass env:STORE_PASSWORD --key-pass env:KEY_PASSWORD --out "MeshMessenger-v$VERSION_NAME.apk" "$OUT/aligned.apk"
"$BT/apksigner" verify --verbose "MeshMessenger-v$VERSION_NAME.apk"
"$BT/aapt2" dump badging "MeshMessenger-v$VERSION_NAME.apk" | sed -n "1,25p"
sha256sum "MeshMessenger-v$VERSION_NAME.apk"; ls -lh "MeshMessenger-v$VERSION_NAME.apk"
