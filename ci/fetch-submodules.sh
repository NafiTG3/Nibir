#!/usr/bin/env bash
# Populates the git submodules that are missing from this repo, pinned to the exact
# commits used by Telegram-Android 13.4.6 (listed in ci/submodules.txt).
set -euo pipefail
while read -r path url sha; do
  [ -z "${path:-}" ] && continue
  if [ -n "$(ls -A "$path" 2>/dev/null)" ]; then echo "skip $path (not empty)"; continue; fi
  echo "== $path @ ${sha:0:10}"
  mkdir -p "$path"
  git -C "$path" init -q
  git -C "$path" remote add origin "$url"
  for try in 1 2 3; do
    if git -C "$path" fetch -q --depth 1 origin "$sha"; then break; fi
    echo "retry $try"; sleep 5
    [ "$try" = 3 ] && { echo "FAILED to fetch $path"; exit 1; }
  done
  git -C "$path" checkout -q FETCH_HEAD
  rm -rf "$path/.git"
done < ci/submodules.txt
