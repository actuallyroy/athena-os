#!/bin/bash
cd ~/aosp
export USE_CCACHE=0
unset CCACHE_EXEC CCACHE_DIR CC_WRAPPER CXX_WRAPPER
source build/envsetup.sh
lunch sdk_phone64_x86_64-trunk_staging-userdebug
m AthenaHarness
echo "BUILD_EXIT=$?"
