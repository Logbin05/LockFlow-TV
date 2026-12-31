#!/bin/bash
# Сборка LockFlow-TV без Gradle:
#   Rust-ядро (cargo: armv7 + arm64) -> aapt2 -> javac -> d8 -> zip (+ liblockflow.so) -> zipalign -> apksigner
# Одна сборка для Android 4.4 … 16: компилируем с API 36, целевой API 35 (иначе
# Android 14+ откажется устанавливать), минимальный — 19.
set -euo pipefail
cd "$(dirname "$0")"
ROOT="$(pwd)"

export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
export PATH="$JAVA_HOME/bin:$HOME/.cargo/bin:$PATH"
SDK="${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}"
BT="$SDK/build-tools/34.0.0"
ANDROID_JAR="$SDK/platforms/android-36/android.jar"
MIN_SDK=19
TARGET_SDK=35
# Версия одна на всё — из core/Cargo.toml; код версии растёт вместе с ней (2.2.0 -> 20200)
VERSION_NAME=$(sed -n 's/^version = "\(.*\)"/\1/p' core/Cargo.toml | head -1)
IFS=. read -r V_MAJOR V_MINOR V_PATCH <<< "$VERSION_NAME"
VERSION_CODE=$((V_MAJOR * 10000 + V_MINOR * 100 + V_PATCH))
# id приложения не меняем: с ним LockFlow-TV обновляется поверх установленной версии
APP_ID=com.local.tvhome
APK="$ROOT/LockFlow-TV.apk"
# По умолчанию — оба процессора: 32-битный ARM (старые ТВ) и 64-битный (новые, в т.ч.
# без поддержки 32 бит). ABI=arm64 ./build.sh — быстрая сборка для эмулятора на Mac.
ABI="${ABI:-all}"
if [ "$ABI" = "arm64" ]; then
    TARGETS="arm64-v8a:aarch64-linux-android"
    APK="$ROOT/build-preview/LockFlow-TV-preview.apk"
    mkdir -p "$ROOT/build-preview"
else
    TARGETS="armeabi-v7a:armv7-linux-androideabi arm64-v8a:aarch64-linux-android"
fi
OUT="$ROOT/build"

rm -rf "$OUT"
mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex"

echo "==> Rust-ядро"
for pair in $TARGETS; do
    abi="${pair%%:*}"; target="${pair##*:}"
    (cd core && cargo build --release --target "$target" --lib --quiet)
    mkdir -p "$OUT/apk/lib/$abi"
    cp "core/target/$target/release/liblockflow.so" "$OUT/apk/lib/$abi/"
done

echo "==> Ресурсы"
"$BT/aapt2" compile --dir android/res -o "$OUT/res.zip"
"$BT/aapt2" link "$OUT/res.zip" \
    -I "$ANDROID_JAR" \
    --manifest android/AndroidManifest.xml \
    --min-sdk-version $MIN_SDK --target-sdk-version $TARGET_SDK \
    --version-code $VERSION_CODE --version-name $VERSION_NAME \
    --rename-manifest-package "$APP_ID" \
    --java "$OUT/gen" \
    -o "$OUT/unsigned.apk"

echo "==> Java"
javac -source 8 -target 8 -Xlint:-options -encoding UTF-8 \
    -bootclasspath "$ANDROID_JAR:$BT/core-lambda-stubs.jar" \
    -d "$OUT/classes" \
    $(find android/src "$OUT/gen" -name '*.java')

echo "==> DEX"
"$BT/d8" --release --min-api $MIN_SDK --lib "$ANDROID_JAR" \
    --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')
cp "$OUT/dex/classes.dex" "$OUT/apk/"
(cd "$OUT/apk" && zip -qr ../unsigned.apk classes.dex lib)

echo "==> Подпись"
KEYSTORE="${KEYSTORE:-$HOME/.android/tvlauncher.keystore}"
if [ ! -f "$KEYSTORE" ]; then
    mkdir -p "$(dirname "$KEYSTORE")"
    keytool -genkeypair -keystore "$KEYSTORE" -storepass android -keypass android \
        -alias tvlauncher -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=TV Launcher" >/dev/null 2>&1
fi
"$BT/zipalign" -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android \
    --min-sdk-version $MIN_SDK --out "$APK" "$OUT/aligned.apk"
"$BT/apksigner" verify --min-sdk-version $MIN_SDK "$APK"
rm -f "$APK.idsig"

echo "==> Готово: $APK — LockFlow-TV $VERSION_NAME ($VERSION_CODE), $(du -h "$APK" | cut -f1)"
