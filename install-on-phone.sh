#!/bin/sh
# Builds the release APK and installs it on the phone connected over adb.
# Usage: ./install-on-phone.sh   (uses $ANDROID_HOME, or ~/android-sdk if it isn't set)
set -e

cd "$(dirname "$0")"

SDK_DIR="${ANDROID_HOME:-$HOME/android-sdk}"
APK=app/build/outputs/apk/release/app-release.apk
PACKAGE=com.wrick.DacVolumeFix

if [ ! -d "$SDK_DIR" ]; then
    echo "Android SDK not found at $SDK_DIR. Set ANDROID_HOME to its folder." >&2
    exit 1
fi

if ! adb get-state >/dev/null 2>&1; then
    echo "No phone found. Connect it with USB debugging on, then check 'adb devices'." >&2
    exit 1
fi

echo "sdk.dir=$SDK_DIR" > local.properties
chmod +x gradlew
./gradlew assembleRelease

if ! adb install -r "$APK"; then
    echo "Install failed. If the phone has a copy signed with a different key," >&2
    echo "uninstall it first with: adb uninstall $PACKAGE" >&2
    exit 1
fi

adb shell dumpsys package "$PACKAGE" | grep -m1 versionName
