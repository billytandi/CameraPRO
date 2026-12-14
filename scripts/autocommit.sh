#!/usr/bin/env bash
# Safety-net commit used by the scheduled automation. Commits only if the
# working tree actually has changes, then pushes main.
set -euo pipefail
cd "$(dirname "$0")/.."

if ! git rev-parse --is-inside-work-tree >/dev/null 2>&1; then
  echo "Not a git repository: $(pwd)" >&2
  exit 1
fi

if [ -z "$(git status --porcelain)" ]; then
  echo "No changes; nothing to commit."
  exit 0
fi

git add -A
git commit -m "chore: routine snapshot $(date '+%Y-%m-%d %H:%M')"
git push origin main
