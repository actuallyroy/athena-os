#!/usr/bin/env bash
# Boot smoke-test for the Athena minimal OS.
# Boots run.sh in QEMU under a timeout, captures the serial console to a log,
# and asserts the kernel reached our /init banner ("Athena OS") and a shell.
# Exits 0 on success, non-zero with a clear message otherwise.
# QEMU is always killed at the end — this never hangs.
set -uo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
RUN="$DIR/run.sh"
LOG="${ATHENA_SMOKE_LOG:-$DIR/out/smoke-test.log}"
TIMEOUT="${ATHENA_SMOKE_TIMEOUT:-60}"   # seconds to allow for boot

# Markers that prove a successful boot.
BANNER_RE='Athena OS'                         # printed by /init
# Shell reached: busybox 'exec /bin/sh' prints either the tty/job-control
# notice or the interactive prompt.
SHELL_RE="can't access tty|job control turned off|/ #|# $"

fail() { echo "SMOKE-TEST FAIL: $*" >&2; echo "  (serial log: $LOG)" >&2; exit 1; }

[ -x "$RUN" ] || chmod +x "$RUN" 2>/dev/null || true
[ -f "$RUN" ] || fail "run.sh not found at $RUN"
[ -f "$DIR/out/Image" ] || fail "kernel image missing: $DIR/out/Image (run build.sh first)"
[ -f "$DIR/out/initramfs.cpio.gz" ] || fail "initramfs missing: $DIR/out/initramfs.cpio.gz (run build.sh first)"

mkdir -p "$(dirname "$LOG")"
: > "$LOG"

echo "Booting Athena OS in QEMU (timeout ${TIMEOUT}s)..." >&2

# Run QEMU in the background with no stdin (serial console -> log).
# -no-reboot in run.sh means a kernel panic stops rather than loops.
( "$RUN" < /dev/null ) > "$LOG" 2>&1 &
QEMU_PGID=$!

# Poll the log until both markers appear or the timeout elapses.
ok=1
elapsed=0
while [ "$elapsed" -lt "$TIMEOUT" ]; do
  if ! kill -0 "$QEMU_PGID" 2>/dev/null; then
    # QEMU exited on its own (panic / early exit) — stop waiting and assert on the log.
    break
  fi
  if grep -Eq "$BANNER_RE" "$LOG" && grep -Eq "$SHELL_RE" "$LOG"; then
    ok=0
    break
  fi
  sleep 1
  elapsed=$((elapsed + 1))
done

# Always tear QEMU (and any child) down.
if kill -0 "$QEMU_PGID" 2>/dev/null; then
  kill -TERM "$QEMU_PGID" 2>/dev/null
  sleep 1
  kill -KILL "$QEMU_PGID" 2>/dev/null
fi
# Belt-and-suspenders: reap stray qemu started by this run.
pkill -f "qemu-system-aarch64.*$DIR/out/Image" 2>/dev/null || true
wait "$QEMU_PGID" 2>/dev/null || true

# Final assertion against the captured log (covers the "exited early" path too).
if ! grep -Eq "$BANNER_RE" "$LOG"; then
  fail "kernel never reached the Athena /init banner (\"Athena OS\") within ${TIMEOUT}s"
fi
if ! grep -Eq "$SHELL_RE" "$LOG"; then
  fail "/init banner seen but shell never came up (no /bin/sh prompt) within ${TIMEOUT}s"
fi

echo "SMOKE-TEST PASS: kernel booted, /init banner and shell reached." >&2
echo "  (serial log: $LOG)" >&2
exit 0
