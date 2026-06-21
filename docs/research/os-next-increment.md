# OS Next Increment — Networking + Persistent ext4 Rootfs

**Worker ATLAS.** Spec only — does **not** modify the live build (currently compiling).
Targets the existing arm64 `qemu-system-aarch64 -M virt` setup in `osbuild/`
(`build.sh`, `init`, `run.sh`). Two additions:

- **(a) Networking** — virtio-net NIC + DHCP via BusyBox `udhcpc`.
- **(b) Persistent rootfs** — boot from an ext4 disk image instead of the throwaway
  initramfs (initramfs becomes a tiny shim that just mounts the real root).

> **Good news on kernel config:** arm64 `make defconfig` already enables the bulk of
> what we need — `CONFIG_VIRTIO`, `CONFIG_VIRTIO_PCI`, `CONFIG_VIRTIO_NET`,
> `CONFIG_VIRTIO_BLK`, `CONFIG_EXT4_FS`, and the `PCI_HOST_GENERIC` controller used by
> QEMU `virt`. So the kernel side is mostly *verification*, not new work. The real work
> is BusyBox applets, the DHCP script, the rootfs image, and QEMU flags. We keep the
> kernel on `defconfig` and only add a small `scripts/config` override pass to *guarantee*
> the needed options are `=y` (built-in, not modules — we have no module-loading in initramfs).

---

## 1. Kernel configs to enable (verify built-in `=y`)

After `make defconfig`, before `make Image`, force these on with the in-tree helper so a
future defconfig change can't silently drop them. They are almost all already `=y` in
arm64 defconfig; this just pins them.

```bash
# in build.sh, inside linux-${KVER}, AFTER `make defconfig`
cd "linux-${KVER}"
make defconfig >/dev/null
./scripts/config --file .config \
  -e CONFIG_VIRTIO            -e CONFIG_VIRTIO_PCI       -e CONFIG_VIRTIO_MMIO \
  -e CONFIG_VIRTIO_NET        -e CONFIG_VIRTIO_BLK \
  -e CONFIG_PCI               -e CONFIG_PCI_HOST_GENERIC \
  -e CONFIG_EXT4_FS           -e CONFIG_EXT4_USE_FOR_EXT2 \
  -e CONFIG_INET             \
  -e CONFIG_DEVTMPFS          -e CONFIG_DEVTMPFS_MOUNT \
  -e CONFIG_UNIX             \
  -e CONFIG_NET              -e CONFIG_NETDEVICES
make olddefconfig >/dev/null      # resolve any newly-implied symbols
make -j"$JOBS" Image >/dev/null
```

Rationale per option:
| Config | Why |
|---|---|
| `VIRTIO`, `VIRTIO_PCI`, `VIRTIO_MMIO` | virtio transport on the `virt` machine (PCI by default; MMIO as fallback). |
| `VIRTIO_NET` | the NIC QEMU exposes via `-netdev`/`-device virtio-net`. |
| `VIRTIO_BLK` | the persistent disk QEMU exposes via `-drive`/`-device virtio-blk`. |
| `PCI`, `PCI_HOST_GENERIC` | the ECAM PCI host bridge on arm64 `virt`; without it virtio-pci devices don't enumerate. |
| `EXT4_FS` | mount the persistent rootfs. |
| `INET`, `NET`, `NETDEVICES`, `UNIX` | TCP/IP stack + netdev core. |
| `DEVTMPFS(+_MOUNT)` | `/dev` auto-populated (already used by `init`). Helps `/dev/vda` appear. |

Everything above is `=y` in stock arm64 defconfig today; the `--enable` calls are
insurance + documentation, not expected diffs. **Do not build any as modules** — there is
no `modprobe`/`/lib/modules` in our image.

---

## 2. BusyBox applets to enable

`make defconfig` for BusyBox already includes `ip`, `ifconfig`, `route`, `mount`,
`udhcpc`, and `mdev`. The one thing that is **off by default and must be turned on** is the
bundled **udhcpc default script** is *not* shipped — BusyBox expects
`/usr/share/udhcpc/default.script` to exist on the rootfs (we provide it in §4).

Pin these in `build.sh` after `make defconfig` for BusyBox:

```bash
# in build.sh, inside busybox-${BBVER}, AFTER `make defconfig` and the CONFIG_STATIC edit
./scripts/config -e CONFIG_UDHCPC -e CONFIG_IFCONFIG -e CONFIG_IP \
                 -e CONFIG_ROUTE  -e CONFIG_MOUNT    -e CONFIG_MKDIR \
                 -e CONFIG_SWITCH_ROOT -e CONFIG_MDEV
# (BusyBox ships its own scripts/config helper too)
make oldconfig >/dev/null
```

Key applets and role:
- **`udhcpc`** — DHCP client; brings up the lease on the virtio NIC.
- **`ifconfig`/`ip`/`route`** — interface + route config (the udhcpc script uses these).
- **`switch_root`** — pivot from the initramfs shim into the ext4 root (§5).
- **`mount`, `mkdir`, `mdev`** — already present; needed for the new mount flow.

Confirm `CONFIG_STATIC=y` still holds after these edits (the existing `sed` line).

---

## 3. QEMU flags (`run.sh`)

Add a virtio NIC and a virtio block disk. Two boot modes are described; **Mode B
(persistent rootfs) is the target**, Mode A is kept for fallback/debug.

```bash
#!/bin/bash
set -euo pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
DISK="$DIR/out/rootfs.ext4"

qemu-system-aarch64 \
  -M virt \
  -cpu cortex-a72 \
  -smp 2 \
  -m 512 \
  -kernel "$DIR/out/Image" \
  -initrd "$DIR/out/initramfs.cpio.gz" \
  -drive file="$DISK",if=none,format=raw,id=hd0 \
  -device virtio-blk-pci,drive=hd0 \
  -netdev user,id=net0,hostfwd=tcp::2222-:22 \
  -device virtio-net-pci,netdev=net0 \
  -append "console=ttyAMA0 root=/dev/vda rootfstype=ext4 rw rdinit=/init" \
  -nographic \
  -no-reboot
```

Notes:
- **`-netdev user,...`** = QEMU SLIRP user-mode networking. Guest gets `10.0.2.15`, gateway
  `10.0.2.2`, DNS `10.0.2.3` — no host root/bridge needed, perfect for a dev spike.
  `hostfwd=tcp::2222-:22` forwards host:2222 → guest:22 for later SSH; harmless now.
- **`-device virtio-blk-pci`** → guest sees the disk as **`/dev/vda`**.
- We still pass `-initrd` and `rdinit=/init`: the initramfs becomes a **shim** that mounts
  `/dev/vda` and `switch_root`s into it (§5). `root=/dev/vda` in `-append` documents intent
  and is read by our shim (it doesn't auto-mount since we use `rdinit`).
- For a pure-initramfs fallback (Mode A, no disk), drop the `-drive`/`root=` lines — the
  current `init` still works unchanged.

---

## 4. New file: `osbuild/udhcpc.script`

BusyBox `udhcpc` calls an external script on each DHCP event. Add this file and have
`build.sh` install it to `/usr/share/udhcpc/default.script` (mode 0755) on the rootfs.

```sh
#!/bin/sh
# Minimal udhcpc handler for Athena OS. Args: $1 = action.
[ -n "$interface" ] || interface=eth0
case "$1" in
  deconfig)
    ifconfig "$interface" 0.0.0.0
    ;;
  bound|renew)
    ifconfig "$interface" "$ip" netmask "${subnet:-255.255.255.0}"
    if [ -n "$router" ]; then
      route del default gw 0.0.0.0 dev "$interface" 2>/dev/null
      for r in $router; do route add default gw "$r" dev "$interface"; done
    fi
    : > /etc/resolv.conf
    for d in $dns; do echo "nameserver $d" >> /etc/resolv.conf; done
    ;;
esac
exit 0
```

---

## 5. New file: `osbuild/init.rootfs` (initramfs shim) + bring-up

Split responsibilities:
- **`init` (initramfs, the shim)** — mount `/dev`, find `/dev/vda`, fsck/mount it, then
  `switch_root` into the real root.
- **`/sbin/athena-net` (on the ext4 root)** — brings up networking; called from the
  rootfs init.

### 5a. initramfs shim (`osbuild/init.rootfs`, installed as `/init` in the cpio)
```sh
#!/bin/sh
# Athena initramfs shim: pivot into the persistent ext4 root on /dev/vda.
mount -t proc     none /proc
mount -t sysfs    none /sys
mount -t devtmpfs none /dev 2>/dev/null

ROOT=/dev/vda
mkdir -p /mnt/root
# devtmpfs should have created /dev/vda; small settle loop just in case
for i in 1 2 3 4 5; do [ -b "$ROOT" ] && break; sleep 1; done

if mount -t ext4 -o rw "$ROOT" /mnt/root 2>/dev/null; then
  echo "[athena] mounted $ROOT as persistent root"
  exec switch_root /mnt/root /sbin/init
else
  echo "[athena] WARN: could not mount $ROOT — falling back to initramfs shell"
  exec /bin/sh
fi
```

### 5b. rootfs init (`/sbin/init` on the ext4 image — reuse current banner + net bring-up)
Keep the existing ASCII banner from the current `init`, then add networking before the
shell:
```sh
# ... existing banner echoes ...
echo "  [athena] bringing up network (virtio-net + udhcpc)..."
ifconfig lo 127.0.0.1 up 2>/dev/null
ifconfig eth0 up 2>/dev/null
udhcpc -i eth0 -t 5 -n -q 2>/dev/null && \
  echo "  [athena] DHCP lease: $(ifconfig eth0 | awk '/inet addr/{print $2}')" || \
  echo "  [athena] DHCP failed — no network"
echo ""
exec /bin/sh
```
(`-n` = exit if no lease so boot never hangs; drop `-n -q`, add `-b` to background-retry
once we trust it.)

---

## 6. `build.sh` additions — build the ext4 rootfs image

Add a new stage **after** the busybox install, **alongside** (not replacing) the existing
initramfs assembly. New host dep: `e2fsprogs` (`mkfs.ext4`). Building an ext4 image
unprivileged is done with `mke2fs -d` (populate-from-directory, **no loop mount / no
root needed** — works in the build container).

```bash
# add to apt-get install line:  e2fsprogs

echo "==> assemble persistent rootfs tree"
rm -rf rootfs && mkdir -p rootfs/{bin,sbin,etc,proc,sys,dev,mnt,root,tmp,usr/share/udhcpc}
cp -a "busybox-${BBVER}/_install/." rootfs/
cp /out/init.full      rootfs/sbin/init          # the banner+net init (§5b)
cp /out/udhcpc.script  rootfs/usr/share/udhcpc/default.script
chmod +x rootfs/sbin/init rootfs/usr/share/udhcpc/default.script
echo "nameserver 10.0.2.3" > rootfs/etc/resolv.conf

echo "==> create ext4 image (256M, populated, unprivileged)"
mke2fs -q -t ext4 -L athena-root -d rootfs -b 1024 /out/rootfs.ext4 256M

echo "==> assemble initramfs shim"
rm -rf initramfs && mkdir -p initramfs/{bin,sbin,etc,proc,sys,dev,mnt}
cp -a "busybox-${BBVER}/_install/." initramfs/
cp /out/init.rootfs initramfs/init       # the shim (§5a)
chmod +x initramfs/init
( cd initramfs && find . -print0 | cpio --null -ov --format=newc 2>/dev/null | gzip -9 > /out/initramfs.cpio.gz )
```

**Persistence semantics:** `rootfs.ext4` is created once and reused across boots; QEMU
opens it `rw` so writes survive reboot. To reset, delete `out/rootfs.ext4` and rebuild
(or re-run only the `mke2fs` stage). Consider `-snapshot` in QEMU for throwaway test runs.
The files staged into `/out` (`init.full`, `init.rootfs`, `udhcpc.script`) must be added to
whatever bind-mounts/copies `run.sh`/container setup uses for `init` today.

---

## 7. Validation checklist (post-build, in QEMU)

1. **Disk visible:** `ls -l /dev/vda` exists; shim prints "mounted /dev/vda as persistent root".
2. **Pivoted:** `mount | grep ' / '` shows `/dev/vda on / type ext4 (rw)`.
3. **Persistence:** `echo hi > /root/marker; poweroff -f`, reboot, `cat /root/marker` → `hi`.
4. **NIC up:** `ifconfig eth0` shows `10.0.2.15`.
5. **DHCP:** boot log shows the lease line; `cat /etc/resolv.conf` has `nameserver 10.0.2.3`.
6. **Connectivity:** `ping -c1 10.0.2.2` (gateway) succeeds. (SLIRP blocks ICMP to outside
   by default — test outbound with a TCP tool later, e.g. `wget` once added.)
7. **Host forward:** from host `nc -vz localhost 2222` once an SSH/listener exists.

---

## 8. Risks / gotchas

- **`-n` on udhcpc** is essential first — without it, a NIC with no DHCP server hangs boot.
- **`/dev/vda` race:** if devtmpfs is slow, the settle loop in the shim covers it; if it
  still fails, add `mdev -s` before the mount.
- **ext4 block size:** `-b 1024` keeps a 256M image small; bump size before adding real
  payloads. `mke2fs -d` requires a reasonably recent e2fsprogs (Ubuntu 22.04 is fine).
- **Two init files now exist** (`init.rootfs` shim vs `init.full` real init) — don't
  confuse them; the old single `osbuild/init` is superseded by these two.
- **virtio-mmio vs pci:** `virt` defaults to virtio-pci; if a device doesn't appear, the
  fallback is `-global virtio-mmio.force-legacy=false` or switching to `...-device,...` on
  an mmio transport — but PCI should just work with `PCI_HOST_GENERIC`.
- **No outbound ICMP via SLIRP** — don't treat a failed external `ping` as "no network";
  test with TCP.
