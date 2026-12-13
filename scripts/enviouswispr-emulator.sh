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
GPU_MODE="${GPU_MODE#"${GPU_MODE%%[![:space:]]*}"}"
GPU_MODE="${GPU_MODE%"${GPU_MODE##*[![:space:]]}"}"
if [[ -z "$GPU_MODE" ]]; then
  echo "Refusing empty EW_EMULATOR_GPU." >&2
  exit 2
fi
APK_PATH="$PROJECT_ROOT/app/build/outputs/apk/debug/app-debug.apk"

# Fail closed on non-emulator serials (e.g. a connected physical phone). Require a decimal even
# console port (5554..5680, no leading zero) and compute gRPC port = console + 3000.
if [[ "$SERIAL" =~ ^emulator-([1-9][0-9]*)$ ]]; then
  CONSOLE_PORT="${BASH_REMATCH[1]}"
  GRPC_PORT=$(( CONSOLE_PORT + 3000 ))
else
  echo "Refusing non-emulator serial '$SERIAL' (this script only targets emulator-<port>)." >&2
  exit 2
fi
if (( CONSOLE_PORT < 5554 || CONSOLE_PORT > 5680 || CONSOLE_PORT % 2 != 0 || GRPC_PORT < 1024 || GRPC_PORT > 65535 )); then
  echo "Invalid console/gRPC port ($CONSOLE_PORT / $GRPC_PORT) derived from '$SERIAL'." >&2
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
  "$EMULATOR" -avd "$AVD_NAME" -port "$CONSOLE_PORT" -gpu "$GPU_MODE" -no-boot-anim -allow-host-audio -grpc "$GRPC_PORT" \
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

if [[ "$("$ADB" -s "$SERIAL" shell getprop ro.kernel.qemu 2>/dev/null | tr -d '\r' || true)" != "1" ]]; then
  echo "Refusing '$SERIAL': target did not report ro.kernel.qemu=1." >&2
  exit 2
fi

# Verify the EmulatorController gRPC endpoint is live before mutating or reporting readiness.
RESTART_HINT="Stop $SERIAL and rerun EW_EMULATOR_SERIAL=$SERIAL EW_AVD_NAME=$AVD_NAME scripts/enviouswispr-emulator.sh"
if [[ "$SERIAL" == "emulator-5554" ]]; then
  RESTART_HINT="$RESTART_HINT (or wispr_eyes.launch_emulator(avd='$AVD_NAME', restart=True))"
fi
if command -v grpcurl >/dev/null 2>&1 && [[ -f "$SDK_ROOT/emulator/lib/emulator_controller.proto" ]]; then
  if ! grpcurl -plaintext -import-path "$SDK_ROOT/emulator/lib" -proto emulator_controller.proto \
      "localhost:$GRPC_PORT" android.emulation.control.EmulatorController/getStatus >/dev/null 2>&1; then
    echo "Emulator $SERIAL is running without EmulatorController gRPC on localhost:$GRPC_PORT. $RESTART_HINT." >&2
    exit 1
  fi
elif ! python3 -c "import socket, sys; s = socket.create_connection(('127.0.0.1', int(sys.argv[1])), 2); s.close()" "$GRPC_PORT" >/dev/null 2>&1; then
  echo "Emulator $SERIAL is running without a listener on localhost:$GRPC_PORT. $RESTART_HINT." >&2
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

if [[ "$SERIAL" == "emulator-5554" ]]; then
  echo "EnviousWispr is ready on $SERIAL ($AVD_NAME, gpu=$GPU_MODE, grpc=$GRPC_PORT). Use scripts/uat/wispr_eyes.py to drive voice takes over gRPC."
else
  echo "EnviousWispr is ready on $SERIAL ($AVD_NAME, gpu=$GPU_MODE, grpc=$GRPC_PORT). Note: wispr_eyes.py targets emulator-5554 / localhost:8554."
fi
