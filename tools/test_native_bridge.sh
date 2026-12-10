#!/bin/sh
# Shell unit test of the ARM native-bridge choice in usb/hook.sh (NATIVE_BRIDGE=auto|houdini|ndk), on a fake /new tree.
#   sh tools/test_native_bridge.sh
# Pulls the block between "# --- native bridge" and "# --- end native bridge ---" out of hook.sh, so what is tested is what boots.
set -u
HERE=$(cd "$(dirname "$0")" && pwd)
T=$(mktemp -d "${TMPDIR:-/tmp}/nbridge.XXXXXX"); trap 'rm -rf "$T"' EXIT
sed -n '/^# --- native bridge/,/^# --- end native bridge ---/p' "$HERE/../usb/hook.sh" > "$T/block.sh"
[ -s "$T/block.sh" ] || { echo "FAIL: marker block not found in hook.sh"; exit 1; }
fails=0
log() { echo "$*" >> "$T/log"; }
# mount --bind SRC DST: copy instead, so the result can be read back
mount() { [ "$1" = --bind ] && cp "$2" "$3"; }
TMPDIR=$T/tmp; mkdir -p "$TMPDIR"
. "$T/block.sh"

# $1 = cpu vendor, $2 = prop value in system/build.prop, $3 = libs present (space separated)
mk() {
  rm -rf "$T/new" "$T/log"; mkdir -p "$T/new/system/lib64" "$T/new/vendor"
  echo "vendor_id	: $1" > "$T/cpuinfo"; CPUINFO=$T/cpuinfo
  printf 'ro.foo=1\nro.dalvik.vm.native.bridge=%s\nro.bar=2\n' "$2" > "$T/new/system/build.prop"
  for l in $3; do : > "$T/new/system/lib64/$l"; done
}
check() { if eval "$2"; then echo "ok - $1"; else echo "FAIL: $1"; sed 's/^/  log: /' "$T/log" 2>/dev/null; fails=$((fails+1)); fi; }
prop() { grep '^ro.dalvik.vm.native.bridge=' "$T/new/system/build.prop" | cut -d= -f2; }
both="libhoudini.so libndk_translation.so"

unset NATIVE_BRIDGE
mk GenuineIntel libhoudini.so "$both"; gbos_native_bridge_apply "$T/new"
check "auto on Intel keeps Houdini" '[ "$(prop)" = libhoudini.so ]'
mk AuthenticAMD libhoudini.so "$both"; gbos_native_bridge_apply "$T/new"
check "auto on AMD switches to Berberis" '[ "$(prop)" = libndk_translation.so ] && grep -q "switched to libndk_translation.so in /system/build.prop" "$T/log"'
check "other prop lines are kept" 'grep -q "^ro.foo=1$" "$T/new/system/build.prop" && grep -q "^ro.bar=2$" "$T/new/system/build.prop"'
NATIVE_BRIDGE=ndk
mk GenuineIntel libhoudini.so "$both"; gbos_native_bridge_apply "$T/new"
check "NATIVE_BRIDGE=ndk on Intel switches to Berberis" '[ "$(prop)" = libndk_translation.so ]'
NATIVE_BRIDGE=houdini
mk AuthenticAMD libhoudini.so "$both"; gbos_native_bridge_apply "$T/new"
check "NATIVE_BRIDGE=houdini on AMD keeps Houdini" '[ "$(prop)" = libhoudini.so ]'
mk GenuineIntel libndk_translation.so "$both"; gbos_native_bridge_apply "$T/new"
check "NATIVE_BRIDGE=houdini switches an image whose default is Berberis" '[ "$(prop)" = libhoudini.so ]'
NATIVE_BRIDGE=ndk
mk AuthenticAMD libhoudini.so libhoudini.so; gbos_native_bridge_apply "$T/new"
check "a missing library is never switched to" '[ "$(prop)" = libhoudini.so ] && grep -q "not in this image" "$T/log"'
NATIVE_BRIDGE=bogus
mk AuthenticAMD libhoudini.so "$both"; gbos_native_bridge_apply "$T/new"
check "an unknown value acts as auto" '[ "$(prop)" = libndk_translation.so ]'

# Surface Laptop 7 + patched Berberis VDSO tests
mkdir -p "$T/g/patched"
printf 'PATCHED_VDSO' > "$T/g/patched/libnative_bridge_vdso.so"
echo "Surface Laptop 7" > "$T/dmi"
G=$T/g; DMI_PRODUCT=$T/dmi

mk_vdso() {
  mk "$1" "$2" "$3"
  mkdir -p "$T/new/system/lib64/berberis/arm64" "$T/new/system/lib64/arm64" "$T/new/system/etc/init"
  printf 'ORIG_VDSO' > "$T/new/system/lib64/berberis/arm64/libnative_bridge_vdso.so"
  printf 'ORIG_VDSO' > "$T/new/system/lib64/arm64/libnative_bridge_vdso.so"
  cat > "$T/new/system/etc/init/berberis_arm_or_arm64.rc" <<'RC'
on property:ro.dalvik.vm.native.bridge=libndk_translation.so && property:ro.berberis.is_2nd_native_bridge=true
    mount none /system/lib64/berberis/arm64 /system/lib64/arm64 bind
RC
}

unset NATIVE_BRIDGE
mk_vdso GenuineIntel libhoudini.so "$both"; gbos_native_bridge_apply "$T/new"
check "auto on Intel Surface with patched VDSO picks Berberis" '[ "$(prop)" = libndk_translation.so ]'
check "patched VDSO mounted over berberis/arm64 and arm64" \
  '[ "$(cat "$T/new/system/lib64/berberis/arm64/libnative_bridge_vdso.so")" = PATCHED_VDSO ] && [ "$(cat "$T/new/system/lib64/arm64/libnative_bridge_vdso.so")" = PATCHED_VDSO ]'
check "berberis_arm_or_arm64.rc gets VDSO bind mount" \
  'grep -qF "mount none /system/lib64/berberis/arm64/libnative_bridge_vdso.so /system/lib64/arm64/libnative_bridge_vdso.so bind" "$T/new/system/etc/init/berberis_arm_or_arm64.rc"'

NATIVE_BRIDGE=houdini
mk_vdso GenuineIntel libhoudini.so "$both"; gbos_native_bridge_apply "$T/new"
check "NATIVE_BRIDGE=houdini on Surface keeps Houdini and leaves VDSO/rc untouched" \
  '[ "$(prop)" = libhoudini.so ] && [ "$(cat "$T/new/system/lib64/berberis/arm64/libnative_bridge_vdso.so")" = ORIG_VDSO ] && ! grep -q "libnative_bridge_vdso.so" "$T/new/system/etc/init/berberis_arm_or_arm64.rc"'

[ "$fails" = 0 ] && echo NATIVE_BRIDGE_TEST_PASS || { echo "$fails check(s) failed"; exit 1; }
