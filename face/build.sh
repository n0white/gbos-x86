#!/bin/sh
# Build Surface Laptop 7 IR Face Unlock userspace artifacts:
#   usb/face/libfacecam.so
#   usb/face/face_daemon.dex
# Needs Android NDK r27d + Android SDK (platforms/android-34+ & build-tools/d8).
set -eu
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/.." && pwd)
NDK=${GBOS_NDK:-${ANDROID_NDK_HOME:-${GBOS_ANDROID_DIR:-$HOME/Android}/ndk/android-ndk-r27d}}
CXX=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/clang++
[ -x "$CXX" ] || { echo "missing NDK clang++ at $CXX" >&2; exit 1; }

ORT_AAR=${ORT_AAR:-$ROOT/build/dl/onnxruntime-android-1.20.0.aar}
ORT_INC=$ROOT/face/out/ort_headers
mkdir -p "$ROOT/face/out" "$ROOT/usb/face"
if [ ! -f "$ORT_INC/onnxruntime_c_api.h" ]; then
  [ -f "$ORT_AAR" ] || { echo "missing $ORT_AAR (run ./build.sh first to fetch onnxruntime-android-1.20.0.aar)" >&2; exit 1; }
  python3 - "$ORT_AAR" "$ORT_INC" <<'PY'
import sys, zipfile, os
z = zipfile.ZipFile(sys.argv[1])
os.makedirs(sys.argv[2], exist_ok=True)
for m in z.namelist():
    if m.startswith("headers/") and m.endswith(".h"):
        open(os.path.join(sys.argv[2], os.path.basename(m)), "wb").write(z.read(m))
PY
fi

"$CXX" --target=x86_64-linux-android34 -O2 -shared -fPIC -std=c++17 -static-libstdc++   -I"$ORT_INC" "$HERE/native/facecam_ir.cpp" -llog -ldl -lm -o "$ROOT/usb/face/libfacecam.so"
chmod 0755 "$ROOT/usb/face/libfacecam.so"

SDK=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}
API=$(ls -d "$SDK"/platforms/android-* 2>/dev/null | sort -V | tail -n 1 || true)
BT=$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -n 1 || true)
if [ -n "$API" ] && [ -n "$BT" ] && [ -x "$BT/d8" ] && command -v javac >/dev/null 2>&1; then
  rm -rf "$ROOT/face/out/classes" "$ROOT/face/out/dex"
  mkdir -p "$ROOT/face/out/classes" "$ROOT/face/out/dex"
  javac --release 11 -nowarn -cp "$API/android.jar" -d "$ROOT/face/out/classes" $(find "$HERE/src" -name '*.java')
  "$BT/d8" --min-api 34 --lib "$API/android.jar" --output "$ROOT/face/out/dex" $(find "$ROOT/face/out/classes" -name '*.class')
  cp -f "$ROOT/face/out/dex/classes.dex" "$ROOT/usb/face/face_daemon.dex"
  chmod 0644 "$ROOT/usb/face/face_daemon.dex"
fi
ls -l "$ROOT/usb/face/libfacecam.so" "$ROOT/usb/face/face_daemon.dex"
