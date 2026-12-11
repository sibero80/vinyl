#!/usr/bin/env bash
# Build VinylViz APK and install over ADB (USB or Wireless Debugging).
set -euo pipefail

if [ "$#" -lt 1 ]; then
    echo "Usage: $0 <adb-target-or-ip:port>"
    echo "Example: $0 192.168.1.50:38149"
    exit 1
fi

TARGET="$1"
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APP_DIR="$ROOT_DIR/android-tv"
APK="$APP_DIR/app/build/outputs/apk/debug/app-debug.apk"

cd "$APP_DIR"
./gradlew --no-daemon assembleDebug

if [[ "$TARGET" == *:* ]]; then
    adb connect "$TARGET" || true
fi

adb -s "$TARGET" install -r "$APK"
adb -s "$TARGET" shell am start -n com.vinylviz/.MainActivity
echo "[deploy-tv] Installed and launched VinylViz on $TARGET"
