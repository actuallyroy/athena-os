# Building Project Athena (AI-native Android OS)

This repo contains **only Athena's deltas** — not the AOSP tree (that's ~250 GB, managed by
`repo`). Reconstruct the full OS by syncing AOSP, dropping in our module, applying our framework
patch, and building.

## What's here
```
aosp/vendor/athena/AthenaHarness/   our platform-signed system app:
                                      AthenaConsoleActivity  — the on-device AI assistant (UI + agent loop + voice)
                                      HarnessActivity        — headless-primitives test rig + frame server
                                      MjpegServer            — live workspace stream
aosp/patches/frameworks-base-keepresumed.patch
                                    keep-resumed framework patch (DisplayContent / ActivityRecord / TaskFragment)
host/                               dev scaffold (early prototypes; superseded by the on-device app)
docs/research/                      plans, risk analyses, and the evidence screenshots
azure/                              VM provisioning + build scripts
```

## Prerequisites
- Linux (Ubuntu 22.04), ~16+ cores, 64 GB RAM, **~500 GB disk**, KVM (to run the emulator).
- `repo`, openjdk-17, AOSP build deps (see `azure/cloud-init.yaml`).

## Reconstruct + build
```bash
# 1. sync AOSP at the pinned tag
mkdir aosp && cd aosp
repo init -u https://android.googlesource.com/platform/manifest -b android-latest-release --depth=1
repo sync -c -j$(nproc)        # ~250 GB

# 2. drop in the Athena module
cp -r <this-repo>/aosp/vendor/athena vendor/

# 3. apply the keep-resumed framework patch
cd frameworks/base
git apply <this-repo>/aosp/patches/frameworks-base-keepresumed.patch
cd ../..

# 4. build (USE_CCACHE=0 — ccache conflicts with the build sandbox)
source build/envsetup.sh
lunch sdk_phone64_x86_64-trunk_staging-userdebug
USE_CCACHE=0 m                 # first build ~2.5-3 h on 16 cores
```

## Run
```bash
emulator -no-snapshot -gpu swiftshader_indirect -writable-system -selinux permissive
# install the app as a privileged system app:
adb root && adb remount   # (reboot once if first remount only enables overlayfs, then remount again)
adb push out/.../AthenaHarness.apk /system/priv-app/AthenaHarness/AthenaHarness.apk
adb push out/target/product/*/system/etc/permissions/privapp_whitelist_com.athena.harness.xml /system/etc/permissions/
adb reboot
# provision the LLM endpoint/key the on-device agent reads (NOT committed — see .gitignore):
printf 'AOAI_ENDPOINT=...\nAOAI_KEY=...\nAOAI_DEPLOYMENT=...\n' > athena.conf
adb push athena.conf /data/local/tmp/athena.conf
adb shell am start -n com.athena.harness/.AthenaConsoleActivity   # opens the Athena assistant
```

## What works (see docs/research/phase1a-RESULTS.md)
- Off-screen TRUSTED virtual display + headless 3p-app launch + frame capture + per-display input injection
- On-device GPT-5.5 agent loop (the phone makes the LLM call itself) with text/voice + human approval (`ask_user`)
- **Keep-resumed framework patch**: workspace apps stay visible+rendering even with the physical screen asleep

## Not yet (honest)
- Workspace management is a privileged app, not yet a `system_server` service (the real AthenaWorkspaceManager).
- LLM is a cloud call; a local on-device model is the AI-native end state.
- Validated on the emulator; not yet on a relocked Pixel (see docs/research/risk-play-integrity.md).
