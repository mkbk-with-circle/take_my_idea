#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")"
sdk_home="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
tools="$sdk_home/build-tools/${ANDROID_BUILD_TOOLS:-36.0.0}"
platform="$sdk_home/platforms/${ANDROID_PLATFORM:-android-35}/android.jar"
: "${TODO_KEYSTORE:?Set TODO_KEYSTORE to the APK signing keystore path}"
: "${TODO_KEYSTORE_PASSWORD:?Set TODO_KEYSTORE_PASSWORD}"

build_dir="$(mktemp -d)"
trap 'rm -rf "$build_dir"' EXIT
mkdir -p "$build_dir/classes" "$build_dir/dex" "$build_dir/generated" "$build_dir/native"
dependencies="$PWD/.offline-asr"
test -s "$dependencies/assets/sensevoice.int8.onnx" || { echo "Run android/prepare-offline.sh first" >&2; exit 1; }
unzip -p "$dependencies/sherpa.aar" classes.jar > "$build_dir/sherpa.jar"
unzip -q "$dependencies/sherpa.aar" 'jni/*/*.so' -d "$build_dir/native"
mv "$build_dir/native/jni" "$build_dir/native/lib"
"$tools/aapt" package -f -m -J "$build_dir/generated" -M AndroidManifest.xml -S res -A "$dependencies/assets"     -0 onnx -I "$platform" -F "$build_dir/base.apk"
"${JAVA_HOME:+$JAVA_HOME/bin/}javac" --release 8 -classpath "$platform:$build_dir/sherpa.jar:$dependencies/kotlin-stdlib.jar" -encoding UTF-8 -d "$build_dir/classes" \
    "$build_dir/generated/net/thoughttodo/app/R.java" src/*.java
"${JAVA_HOME:+$JAVA_HOME/bin/}jar" cf "$build_dir/classes.jar" -C "$build_dir/classes" .
"$tools/d8" --min-api 26 --lib "$platform" --output "$build_dir/dex"     "$build_dir/classes.jar" "$build_dir/sherpa.jar" "$dependencies/kotlin-stdlib.jar"
(cd "$build_dir/dex" && "$tools/aapt" add "$build_dir/base.apk" classes*.dex)
(cd "$build_dir/native" && zip -q -0 -r "$build_dir/base.apk" lib)
"$tools/zipalign" -P 16 -f 4 "$build_dir/base.apk" "$build_dir/aligned.apk"
destination="${1:-thought-todo.apk}"
"$tools/apksigner" sign --ks "$TODO_KEYSTORE" --ks-key-alias "${TODO_KEY_ALIAS:-thought-todo}" \
    --ks-pass env:TODO_KEYSTORE_PASSWORD --out "$destination" "$build_dir/aligned.apk"
"$tools/apksigner" verify --verbose "$destination"
