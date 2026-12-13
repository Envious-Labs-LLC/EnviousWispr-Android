#!/usr/bin/env bash
set -euo pipefail

PROJECT_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LOCAL_PROPERTIES="$PROJECT_ROOT/local.properties"
# Default AVD is Android 17 (16 KB page size, Google Play). Android 16 compatibility runs use
# EW_AVD_NAME=EnviousWispr_Android_16, and the minSdk 33 floor check uses
# EW_AVD_NAME=EnviousWispr_Android_33 (bind-and-insert check, not a speech check).
AVD_NAME="${EW_AVD_NAME:-EnviousWispr_Android_17}"
SERIAL="${EW_EMULATOR_SERIAL:-emulator-5554}"
GPU_MODE="${EW_EMULATOR_GPU:-host}"
APK_PATH="$PROJECT_ROOT/app/build/outputs/apk/debug/app-debug.apk"

# Compute gRPC port as console port + 3000 (e.g. emulator-5554 -> 8554) unless EW_GRPC_PORT is set.
if [[ -n "${EW_GRPC_PORT:-}" ]]; then
  GRPC_PORT="$EW_GRPC_PORT"
elif [[ "$SERIAL" =~ ^emulator-([0-9]+)$ ]]; then
  GRPC_PORT=$(( ${BASH_REMATCH[1]} + 3000 ))
else
  echo "Cannot derive gRPC port from serial '$SERIAL'; set EW_GRPC_PORT explicitly." >&2
  exit 2
fi
if ! [[ "$GRPC_PORT" =~ ^[0-9]+$ ]] || (( GRPC_PORT < 1024 || GRPC_PORT > 65535 )); then
  echo "Invalid gRPC port '$GRPC_PORT'." >&2
  exit 2
fi

if [[ ! -f "$LOCAL_PROPERTIES" ]]; then
  echo "Missing $LOCAL_PROPERTIES" >&2
  exit 1
fi

SDK_ROOT="$(sed -n 's/^sdk\.dir=//p' "$LOCAL_PROPERTIES" | head -n 1)"
ADB="$SDK_ROOT/platform-tools/adb"
EMULATOR="$SDK_ROOT/emulator/emulator"

if [[ ! -x "$ADB" || ! -x "$EMULATOR" ]]; then
  echo "Android SDK tools are missing under $SDK_ROOT" >&2
  exit 1
fi

if ! "$ADB" -s "$SERIAL" get-state >/dev/null 2>&1; then
  # -allow-host-audio permits gRPC audio injection and virtual mic use; -grpc exposes the
  # EmulatorController endpoint so wispr_eyes.py keeps the host mic resting OFF and feeds
  # deterministic PCM via injectAudio.
  "$EMULATOR" -avd "$AVD_NAME" -gpu "$GPU_MODE" -no-boot-anim -allow-host-audio -grpc "$GRPC_PORT" \
    >"/tmp/${AVD_NAME}.log" 2>&1 &
fi

for _ in $(seq 1 180); do
  if [[ "$("$ADB" -s "$SERIAL" shell getprop sys.boot_completed 2>/dev/null || true)" == "1" ]]; then
    break
  fi
  sleep 1
done

if [[ "$("$ADB" -s "$SERIAL" shell getprop sys.boot_completed 2>/dev/null || true)" != "1" ]]; then
  echo "Emulator did not finish booting. See /tmp/${AVD_NAME}.log" >&2
  exit 1
fi

if [[ "${1:-}" == "--build" || ! -f "$APK_PATH" ]]; then
  "$PROJECT_ROOT/gradlew" -p "$PROJECT_ROOT" :app:assembleDebug --no-daemon
fi

"$ADB" -s "$SERIAL" install -r "$APK_PATH"
"$ADB" -s "$SERIAL" shell pm grant com.envi.wispr android.permission.RECORD_AUDIO
"$ADB" -s "$SERIAL" shell pm grant com.envi.wispr android.permission.POST_NOTIFICATIONS
"$ADB" -s "$SERIAL" shell settings put secure enabled_accessibility_services \
  com.envi.wispr/com.envi.wispr.paste.PasteAccessibilityService
"$ADB" -s "$SERIAL" shell settings put secure accessibility_enabled 1
"$ADB" -s "$SERIAL" shell svc power stayon true
"$ADB" -s "$SERIAL" shell settings put system screen_off_timeout 2147483647
"$ADB" -s "$SERIAL" shell am start -f 0x14000000 -n com.envi.wispr/.ui.SettingsActivity

echo "EnviousWispr is ready on $SERIAL ($AVD_NAME, gpu=$GPU_MODE, grpc=$GRPC_PORT). Use scripts/uat/wispr_eyes.py to drive voice takes over gRPC."
