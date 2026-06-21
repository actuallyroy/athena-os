#!/bin/bash
# Builds a minimal Linux kernel + BusyBox initramfs for arm64.
# Runs INSIDE an arm64 Ubuntu container. Outputs to /out (bind-mounted to host).
set -euo pipefail

KVER=6.6.52
BBVER=1.36.1
JOBS=$(nproc)
echo "==> deps"
export DEBIAN_FRONTEND=noninteractive
apt-get update -qq
apt-get install -y -qq build-essential bc bison flex libssl-dev libelf-dev \
  libncurses-dev wget cpio xz-utils gcc make >/dev/null

cd /build

echo "==> fetch kernel $KVER"
wget -q "https://cdn.kernel.org/pub/linux/kernel/v6.x/linux-${KVER}.tar.xz"
tar xf "linux-${KVER}.tar.xz"

echo "==> fetch busybox $BBVER"
wget -q "https://busybox.net/downloads/busybox-${BBVER}.tar.bz2"
tar xf "busybox-${BBVER}.tar.bz2"

echo "==> build busybox (static)"
cd "busybox-${BBVER}"
make defconfig >/dev/null
sed -i 's/# CONFIG_STATIC is not set/CONFIG_STATIC=y/' .config
make -j"$JOBS" >/dev/null
make CONFIG_PREFIX=_install install >/dev/null
cd /build

echo "==> assemble initramfs"
rm -rf initramfs && mkdir -p initramfs/{bin,sbin,etc,proc,sys,dev}
cp -a "busybox-${BBVER}/_install/." initramfs/
cp /out/init initramfs/init
chmod +x initramfs/init
( cd initramfs && find . -print0 | cpio --null -ov --format=newc 2>/dev/null | gzip -9 > /out/initramfs.cpio.gz )

echo "==> build kernel $KVER (arm64 defconfig)"
cd "linux-${KVER}"
make defconfig >/dev/null
make -j"$JOBS" Image >/dev/null
cp arch/arm64/boot/Image /out/Image

echo "==> DONE"
ls -la /out/
