#!/usr/bin/env bash
# CameraPRO v0.7.2 test batch (Linux/adb).
# Covers: high-speed 120fps request path, stab regression, BOTH guard,
# MediaStore gallery output, direct cross-cam torch, landscape orientation.
#
# Usage:
#   ./run_v072.sh                 # run all cases
#   ./run_v072.sh hs              # only high-speed cases
#   ./run_v072.sh hevc            # 4K HEVC encoder experiment
#   ./run_v072.sh gallery         # only gallery/orientation/torch cases
#   ./run_v072.sh orientation     # only landscape orientation case
#   LOGDIR=/tmp/mylogs ./run_v072.sh
set -u

ADB=${ADB:-adb}
PKG=com.camerapro.app
ACT=$PKG/.MainActivity
LOGDIR=${LOGDIR:-/tmp/camerapro-v072-logs}
DEVICE_DIR=/sdcard/Android/data/$PKG/files/Movies/CameraPRO_C2
mkdir -p "$LOGDIR"

need_device() {
  if ! $ADB devices | grep -qE '^[^ ]+[[:space:]]+device$'; then
    echo "ERROR: no adb device. Reconnect USB and run '$ADB devices' first." >&2
    exit 1
  fi
}

unlock() {
  $ADB shell input keyevent 224 >/dev/null 2>&1 || true
  $ADB shell wm dismiss-keyguard >/dev/null 2>&1 || true
  $ADB shell input swipe 540 1800 540 800 200 >/dev/null 2>&1 || true
  sleep 1
}

run_case() {
  local name=$1 dur=$2
  shift 2
  echo "### $name"
  unlock
  $ADB shell am force-stop "$PKG" >/dev/null 2>&1 || true
  $ADB logcat -c >/dev/null 2>&1 || true
  $ADB shell am start -n "$ACT" "$@" --ez auto_direct true >/dev/null 2>&1
  sleep $((dur + 14))
  $ADB logcat -d -s CameraPRO:I > "$LOGDIR/$name.log" 2>/dev/null || true
  grep -E "DIRECT-REC (start|WARNING|HIGH-SPEED|HS |orientationHint|chosen|session configured|recorder prepared|prepare failed|prepare retry|recording started|STALL|frames before stop|MEDIA|MediaStore finalized|result|FAIL)|TORCH direct" \
    "$LOGDIR/$name.log" | tail -16
  echo
}

# Common probe flags; no fps/size/full/placement conflicts.
probe=(--ez direct_gallery false)

need_device
echo "Device: $($ADB shell getprop ro.product.model | tr -d '\r') / $($ADB shell getprop ro.build.display.id | tr -d '\r')"
echo "Installed: $($ADB shell dumpsys package $PKG | grep -E 'versionName=' | head -1 | tr -d '\r')"
echo

mode=${1:-all}

if [ "$mode" = all ] || [ "$mode" = hs ]; then
  # Constrained high-speed: createHighSpeedRequestList + setRepeatingBurst.
  run_case hs_id56_1080 6 \
    --es direct_id 56 --es direct_vendor OFF --es direct_placement SESSION_ONLY \
    --ez direct_full false --ei direct_fps 120 \
    --ei direct_session_type 1 --ei direct_maxw 1920 --ei direct_duration 6 "${probe[@]}"
  run_case hs_id56_720 6 \
    --es direct_id 56 --es direct_vendor OFF --es direct_placement SESSION_ONLY \
    --ez direct_full false --ei direct_fps 120 \
    --ei direct_session_type 1 --ei direct_maxw 1280 --ei direct_duration 6 "${probe[@]}"
  run_case hs_id0_1080 6 \
    --es direct_id 0 --es direct_vendor OFF --es direct_placement SESSION_ONLY \
    --ez direct_full false --ei direct_fps 120 \
    --ei direct_session_type 1 --ei direct_maxw 1920 --ei direct_duration 6 "${probe[@]}"
  run_case hs_id20_1080 6 \
    --es direct_id 20 --es direct_vendor OFF --es direct_placement SESSION_ONLY \
    --ez direct_full false --ei direct_fps 120 \
    --ei direct_session_type 1 --ei direct_maxw 1920 --ei direct_duration 6 "${probe[@]}"
fi

if [ "$mode" = all ] || [ "$mode" = hevc ]; then
  # HEVC experiment: 4K60 ID56 drops ~9% with H.264; HEVC may lower encoder pressure.
  run_case hevc_id56_4k30 4 \
    --es direct_id 56 --es direct_vendor OFF --es direct_placement SESSION_ONLY \
    --ez direct_full false --ei direct_fps 30 --ei direct_optical 1 \
    --ei direct_maxw 3840 --ei direct_duration 4 --ez direct_gallery false \
    --ez direct_hevc true
  run_case hevc_id56_4k60 6 \
    --es direct_id 56 --es direct_vendor REC_FPS60_ONLY \
    --es direct_placement BOTH --ez direct_full true --ez direct_ae60 true \
    --ei direct_fps 60 --ei direct_optical 1 --ei direct_maxw 3840 \
    --ei direct_duration 6 --ez direct_gallery false --ez direct_hevc true
fi

if [ "$mode" = all ] || [ "$mode" = stab ]; then
  # Regression: proven 1080p30 stab recipe (session-only + minimal FULL set).
  run_case stab_id52_1080 6 \
    --es direct_id 52 --es direct_vendor BOTH --es direct_placement SESSION_ONLY \
    --ez direct_full true --ei direct_full_mask 128 \
    --ei direct_fps 30 --ei direct_optical 1 --ei direct_maxw 1920 \
    --ei direct_duration 6 --ez direct_gallery false

  # BOTH + stab must be coerced to SESSION_ONLY (repeating stab = 0-frame stall).
  run_case guard_both_id52 6 \
    --es direct_id 52 --es direct_vendor BOTH --es direct_placement BOTH \
    --ez direct_full true --ei direct_full_mask 128 \
    --ei direct_fps 30 --ei direct_optical 1 --ei direct_maxw 1920 \
    --ei direct_duration 6 --ez direct_gallery false
fi

if [ "$mode" = all ] || [ "$mode" = gallery ] || [ "$mode" = extra ]; then
  # MediaStore output must appear under Movies/CameraPRO.
  run_case gallery_id56_4k30 4 \
    --es direct_id 56 --es direct_vendor OFF --es direct_placement SESSION_ONLY \
    --ez direct_full false --ei direct_fps 30 --ei direct_optical 1 \
    --ei direct_maxw 3840 --ei direct_duration 4 --ez direct_gallery true
  echo "--- Movies/CameraPRO ---"
  $ADB shell ls -lt /sdcard/Movies/CameraPRO 2>/dev/null | head -8
  echo

  # Cross-cam torch while the telephoto records (flash ID 0).
  run_case torch_id52_1080 6 \
    --es direct_id 52 --es direct_vendor BOTH --es direct_placement SESSION_ONLY \
    --ez direct_full true --ei direct_full_mask 128 \
    --ei direct_fps 30 --ei direct_optical 1 --ei direct_maxw 1920 \
    --ei direct_duration 6 --ez direct_gallery false --ez direct_torch true
fi

if [ "$mode" = all ] || [ "$mode" = orientation ] || [ "$mode" = extra ]; then
  # Landscape orientation hint: rotate display, record, restore.
  $ADB shell settings put system accelerometer_rotation 0 >/dev/null 2>&1 || true
  $ADB shell settings put system user_rotation 1 >/dev/null 2>&1 || true
  sleep 2
  run_case orientation_landscape 4 \
    --es direct_id 56 --es direct_vendor OFF --es direct_placement SESSION_ONLY \
    --ez direct_full false --ei direct_fps 30 --ei direct_optical 1 \
    --ei direct_maxw 1920 --ei direct_duration 4 --ez direct_gallery true
  $ADB shell settings put system user_rotation 0 >/dev/null 2>&1 || true
  $ADB shell settings put system accelerometer_rotation 1 >/dev/null 2>&1 || true
fi

echo "Logs: $LOGDIR"
$ADB shell ls -lt "$DEVICE_DIR" 2>/dev/null | head -10
