#!/usr/bin/env bash
# Bump CameraPRO version in one place. Usage:
#   ./scripts/bump_version.sh 0.7.5 20
set -euo pipefail
cd "$(dirname "$0")/.."

if [ "$#" -ne 2 ]; then
  echo "Usage: $0 <versionName> <versionCode>" >&2
  echo "Example: $0 0.7.5 20" >&2
  exit 2
fi

version="$1"
code="$2"

case "$version" in
  *[!0-9A-Za-z.+-]*|'') echo "Invalid versionName: $version" >&2; exit 2 ;;
esac
case "$code" in
  *[!0-9]*|'') echo "Invalid versionCode: $code" >&2; exit 2 ;;
esac

tmp="$(mktemp)"
awk -v v="$version" -v c="$code" '
  /^versionName=/ { print "versionName=" v; next }
  /^versionCode=/ { print "versionCode=" c; next }
  { print }
' version.properties > "$tmp"
mv "$tmp" version.properties

echo "versionName=$version"
echo "versionCode=$code"
echo "Jangan lupa tambahkan entri di CHANGELOG.md, lalu build dan tag v$version."
