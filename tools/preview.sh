#!/bin/bash
# Предпросмотр интерфейса ТВ в эмуляторе на Mac (arm64-сборка ядра, только для разработки).
#   tools/preview.sh start                 — запустить эмулятор lockflow-tv (1920×1080) без окна
#   tools/preview.sh shot home DPAD_LEFT   — собрать, поставить, нажать клавиши, снять скриншот
#   NO_BUILD=1 tools/preview.sh shot grid DPAD_DOWN
# Скриншоты — в build-preview/<имя>.png. Клавиши: DPAD_UP, MENU, BACK, sleep2, longDPAD_CENTER…
set -e
cd "$(dirname "$0")/.."
SDK=/opt/homebrew/share/android-commandlinetools
ADB=$SDK/platform-tools/adb
OUT=build-preview
mkdir -p "$OUT"

if [ "$1" = "start" ]; then
    nohup "$SDK/emulator/emulator" -avd lockflow-tv -no-window -no-audio -no-boot-anim \
        -gpu swiftshader_indirect -no-snapshot > "$OUT/emulator.log" 2>&1 &
    "$ADB" wait-for-device
    until [ "$("$ADB" shell getprop sys.boot_completed | tr -d '\r')" = "1" ]; do sleep 2; done
    echo "Эмулятор готов"
    exit 0
fi

[ "$1" = "shot" ] || { echo "Использование: tools/preview.sh start | shot <имя> [клавиши…]"; exit 1; }
NAME=$2; shift 2
if [ -z "${NO_BUILD:-}" ]; then
    ABI=arm64 ./build.sh | tail -1
    "$ADB" install -r "$OUT/LockFlow-TV-preview.apk" >/dev/null
    "$ADB" shell am force-stop com.local.tvhome
    "$ADB" shell am start -n com.local.tvhome/com.local.tvlauncher.MainActivity >/dev/null
    sleep 5
fi
for k in "$@"; do
    case "$k" in
        sleep*) sleep "${k#sleep}" ;;
        long*) "$ADB" shell input keyevent --longpress "KEYCODE_${k#long}" ;;
        *) "$ADB" shell input keyevent "KEYCODE_$k"; sleep 0.6 ;;
    esac
done
sleep 1.2
"$ADB" exec-out screencap -p > "$OUT/$NAME.png"
echo "$OUT/$NAME.png"
