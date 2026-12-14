#!/usr/bin/env bash
# Install CameraPRO v0.7.2 priv-app module and wait for boot.
# Usage: ./install_v072.sh [module.zip]
set -euo pipefail

ADB=${ADB:-adb}
ZIP=${1:-$HOME/Documents/CameraPro-Windows/camerapro_privapp-v072.zip}

if [ ! -f "$ZIP" ]; then
  echo "ERROR: module zip not found: $ZIP" >&2
  exit 1
fi

echo "Waiting for adb device..."
$ADB wait-for-device
echo "Device: $($ADB shell getprop ro.product.model | tr -d '\r')"

$ADB push "$ZIP" /data/local/tmp/
BASE=$(basename "$ZIP")
$ADB shell su -c "magisk --install-module /data/local/tmp/$BASE"
DOC=$HOME/Documents/CameraPro-Windows/UPDATE_20261214_V072.md
if [ -f "$DOC" ]; then
  $ADB push "$DOC" /sdcard/Documents/ >/dev/null 2>&1 || true
fi
$ADB reboot

echo "Waiting for boot..."
$ADB wait-for-device
for _ in $(seq 1 60); do
  BOOT=$($ADB shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)
  if [ "$BOOT" = "1" ]; then break; fi
  sleep 3
done

$ADB shell dumpsys package com.camerapro.app | grep -E 'versionCode=|versionName=' | head -2
$ADB shell pm path com.camerapro.app
