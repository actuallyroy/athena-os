#!/usr/bin/env bash
# Athena — AOSP fetch + build for the emulator target. Run on the Azure Ubuntu VM.
# Prereqs (installed by cloud-init.yaml): build deps, openjdk-17, repo in ~/bin.
set -euo pipefail

AOSP_DIR="${AOSP_DIR:-$HOME/aosp}"
BRANCH="${AOSP_BRANCH:-android-latest-release}"   # pin to a real tag for reproducibility
LUNCH_TARGET="${LUNCH_TARGET:-sdk_phone64_x86_64-trunk_staging-userdebug}"
JOBS="$(nproc)"

export PATH="$HOME/bin:$PATH"
git config --global user.name  "${GIT_NAME:-Athena Builder}"  >/dev/null 2>&1 || true
git config --global user.email "${GIT_EMAIL:-builder@athena.local}" >/dev/null 2>&1 || true
git config --global color.ui false >/dev/null 2>&1 || true

echo "==> [1/4] repo init ($BRANCH)"
mkdir -p "$AOSP_DIR" && cd "$AOSP_DIR"
repo init -u https://android.googlesource.com/platform/manifest -b "$BRANCH" --depth=1

echo "==> [2/4] repo sync (~250 GB, the long download)"
repo sync -c -j"$JOBS" --no-tags --no-clone-bundle

echo "==> [3/4] lunch $LUNCH_TARGET"
source build/envsetup.sh
lunch "$LUNCH_TARGET"

echo "==> [4/4] build (first build can be hours)"
m -j"$JOBS"

cat <<EOF

==> DONE. Boot the built image in the AOSP emulator with:
      cd $AOSP_DIR && source build/envsetup.sh && lunch $LUNCH_TARGET && emulator

This is the real Layer-1 foundation: a custom OS that boots in the Android
emulator AND runs apps — the thing that is impossible on macOS.
EOF
