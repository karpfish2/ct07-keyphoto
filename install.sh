#!/bin/bash
# Установка на реальный CT07: права на память, вычеркнуть из «режима мыши», запустить.
set -euo pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
PKG=io.github.keyphoto
if [ -z "${ANDROID_SERIAL:-}" ]; then
    ANDROID_SERIAL=$(adb devices | awk 'NR>1 && $2=="device" && $1 !~ /^emulator-/ {print $1; exit}')
    export ANDROID_SERIAL
fi
if [ -z "${ANDROID_SERIAL:-}" ]; then
    echo "нет подключённого телефона (эмулятор не считается)" >&2
    exit 1
fi
"$DIR/scripts/ct07-install.sh" "$DIR/build/app.apk" .EditorActivity
adb shell pm grant $PKG android.permission.READ_EXTERNAL_STORAGE
adb shell pm grant $PKG android.permission.WRITE_EXTERNAL_STORAGE
adb shell am force-stop $PKG
adb shell am start -n $PKG/.EditorActivity >/dev/null
echo "• права выданы, приложение запущено на $ANDROID_SERIAL"
