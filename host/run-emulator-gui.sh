#!/bin/bash
cd ~/aosp
source build/envsetup.sh >/dev/null 2>&1
lunch sdk_phone64_x86_64-trunk_staging-userdebug >/dev/null 2>&1
export PATH=~/aosp/out/host/linux-x86/bin:$PATH
export DISPLAY=:10.0 XAUTHORITY=$HOME/.Xauthority
emulator -no-snapshot -no-audio -gpu swiftshader_indirect -no-boot-anim -writable-system -selinux permissive
