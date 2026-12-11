#!/usr/bin/env bash
set -euo pipefail

SERIAL=""
ASTV_FILE="/sdcard/Movies/AstraDemo/dark_angel_miku_v2_20s_32k_eac_clean_nextgen_qp12_90fps.astv"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --serial)
      SERIAL="${2:?missing serial}"
      shift 2
      ;;
    --file)
      ASTV_FILE="${2:?missing file path}"
      shift 2
      ;;
    -h|--help)
      echo "Usage: $0 [--serial <adb-serial>] [--file <astv-device-path>]"
      exit 0
      ;;
    *)
      echo "Unknown argument: $1" >&2
      exit 2
      ;;
  esac
done

ADB=(adb)
if [[ -n "$SERIAL" ]]; then
  ADB+=(-s "$SERIAL")
fi

echo "[smoke] Resetting com.eriz.astraplayer.xr to fresh-install permission state..."
"${ADB[@]}" shell pm clear com.eriz.astraplayer.xr
"${ADB[@]}" logcat -c

echo "[smoke] Launching AstvOpenXrPlayerActivity (file=$ASTV_FILE)..."
"${ADB[@]}" shell am start -W -n com.eriz.astraplayer.xr/com.astra.xrplayer.AstvOpenXrPlayerActivity \
  -a com.eriz.astraplayer.xr.ACTION_PLAY_ASTV \
  --es astv_source_mode DIRECT_PATH \
  --es astv_source_uri "$ASTV_FILE" \
  --es astv_original_media_uri "$ASTV_FILE" \
  --es astv_media_key smoke_fresh_xr \
  --es astv_title "Smoke Test" \
  --es astv_caller_package "" \
  --es astv_caller_activity ""

sleep 4

LOG_OUT=$("${ADB[@]}" logcat -d -v threadtime)
CRASH_LINES=$(printf '%s\n' "$LOG_OUT" | grep -E "FATAL EXCEPTION|AndroidRuntime.*com\.eriz\.astraplayer\.xr" || true)

if [[ -n "$CRASH_LINES" ]]; then
  echo "[smoke] FAILED: crash detected on fresh XR launch:" >&2
  printf '%s\n' "$CRASH_LINES" >&2
  exit 1
fi

echo "[smoke] PASSED: no FATAL EXCEPTION / AndroidRuntime crash in fresh XR launch."
