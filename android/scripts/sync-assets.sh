#!/usr/bin/env bash
# Copy the web app (../web, sibling of android/) into Android assets.
#   bash android/scripts/sync-assets.sh
# If ../web has no index.html yet, the existing assets (placeholder) are
# kept untouched so the native pipeline can still be built and verified.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ANDROID_DIR="$(dirname "$SCRIPT_DIR")"
ROOT_DIR="$(dirname "$ANDROID_DIR")"
WEB_DIR="$ROOT_DIR/web"
ASSETS="$ANDROID_DIR/app/src/main/assets"

if [ -f "$WEB_DIR/index.html" ]; then
  rm -rf "$ASSETS"
  mkdir -p "$ASSETS"
  cp -r "$WEB_DIR/." "$ASSETS/"
  # Service worker / VCS / deps are not bundled: assets are already
  # offline inside Android, and the web code must skip SW registration.
  rm -f "$ASSETS/sw.js" "$ASSETS/service-worker.js"
  rm -rf "$ASSETS/.git" "$ASSETS/node_modules"
  echo "Assets synced from $WEB_DIR to $ASSETS:"
else
  echo "WARNING: $WEB_DIR/index.html not found; keeping existing assets in $ASSETS"
fi
find "$ASSETS" -type f | sort
