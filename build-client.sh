#!/usr/bin/env bash
# =======================================================
# build-client.sh — Build Android APKs (mobile + tv)
# =======================================================
# Requires: Android SDK, Java 17+
#
# Usage:
#   ./build-client.sh
#
# Outputs:
#   client/mobile/build/outputs/apk/debug/mobile-debug.apk
#   client/tv/build/outputs/apk/debug/tv-debug.apk
#
# Note: First run will download Gradle + Android deps (slow)
# =======================================================

set -euo pipefail
cd "$(dirname "$0")"

echo "=========================================="
echo "  HomeBell Android Client Build"
echo "=========================================="

if [ ! -d "client" ]; then
    echo "✗ client/ directory not found — build Android project first (Step 5-7)"
    exit 1
fi

cd client

# Make sure gradlew exists
if [ ! -f "gradlew" ]; then
    echo "✗ gradlew not found in client/ — run 'gradle wrapper' or create the Android project first"
    exit 1
fi

chmod +x gradlew

echo ""
echo "[1/2] Building mobile APK (debug)..."
./gradlew :mobile:assembleDebug --no-daemon
echo "  ✓ mobile-debug.apk"

echo ""
echo "[2/2] Building tv APK (debug)..."
./gradlew :tv:assembleDebug --no-daemon
echo "  ✓ tv-debug.apk"

echo ""
echo "=========================================="
echo "  ✓ Build complete"
echo "=========================================="
echo "  Mobile APK: client/mobile/build/outputs/apk/debug/mobile-debug.apk"
echo "  TV APK:     client/tv/build/outputs/apk/debug/tv-debug.apk"
echo ""
echo "  Install: adb install -r <apk>"
echo "=========================================="
