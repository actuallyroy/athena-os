#!/bin/bash
# Boots the custom-built Athena minimal OS in QEMU (arm64, headless serial console).
set -euo pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"

qemu-system-aarch64 \
  -M virt \
  -cpu cortex-a72 \
  -smp 2 \
  -m 512 \
  -kernel "$DIR/out/Image" \
  -initrd "$DIR/out/initramfs.cpio.gz" \
  -append "console=ttyAMA0 rdinit=/init" \
  -nographic \
  -no-reboot
