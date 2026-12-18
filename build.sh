#!/bin/bash
set -e

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$SCRIPT_DIR"

# Android SDK location
export ANDROID_HOME="${ANDROID_HOME:-/usr/lib/android-sdk}"
export SDK_ROOT="$ANDROID_HOME"

# Unset proxy env vars that HaioBypass desktop app sets via _JAVA_OPTIONS
# dl.google.com requires the system proxy to resolve Maven artifacts,
# so we let _JAVA_OPTIONS propagate naturally (set by the desktop app).
# If building outside that environment, ensure http_proxy/https_proxy are set.

# Gradle JVM args
export GRADLE_OPTS="${GRADLE_OPTS:--Xmx2048m -Dfile.encoding=UTF-8}"

BUILD_TYPE="${1:-debug}"
# Native ABI: universal (default) packages both arm64-v8a and armeabi-v7a
# cores; arm64-v8a or armeabi-v7a builds a smaller per-ABI APK.
ABI="${2:-${HAIO_ABI:-universal}}"
case "$ABI" in
    universal)   ABI_SUFFIXES=("arm64_v8a" "armeabi_v7a") ;;
    arm64-v8a)   ABI_SUFFIXES=("arm64_v8a") ;;
    armeabi-v7a) ABI_SUFFIXES=("armeabi_v7a") ;;
    *) echo "ERROR: unsupported ABI '$ABI' (use universal, arm64-v8a or armeabi-v7a)"; exit 1 ;;
esac

echo "========================================="
echo " HaioBypass Android Build"
echo " Build type: $BUILD_TYPE"
echo " ABI: $ABI"
echo " SDK: $ANDROID_HOME"
echo "========================================="

# Verify SDK
if [ ! -f "$ANDROID_HOME/platforms/android-34/android.jar" ]; then
    echo "ERROR: Android SDK Platform 34 not found at $ANDROID_HOME/platforms/android-34/"
    echo "Run the SDK setup steps first (see PLAN.md)."
    exit 1
fi

if [ ! -f "$ANDROID_HOME/build-tools/34.0.0/aapt2" ] && [ ! -f "$ANDROID_HOME/build-tools/34.0.0/aapt2.exe" ]; then
    echo "ERROR: Android SDK Build-Tools 34.0.0 not found at $ANDROID_HOME/build-tools/34.0.0/"
    exit 1
fi

# Pre-patch tun2socks ELF header at build time (ET_EXEC -> ET_DYN, TLS alignment)
# This avoids runtime patching on the device which triggers Android 14+ W^X enforcement.
patch_tun2socks() {
    local src="$1"
    if [ ! -f "$src" ]; then
        echo "WARNING: $(basename "$src") not found, skipping ELF pre-patch"
        return
    fi
    echo "Pre-patching tun2socks ELF header: $src"
    python3 - "$src" <<'PYEOF'
import sys, struct

path = sys.argv[1]
with open(path, "rb") as f:
    data = bytearray(f.read())

# ELF header: e_type at offset 16 (2 bytes, little-endian)
e_type = struct.unpack_from("<H", data, 16)[0]
print(f"  e_type before: 0x{e_type:04X} (ET_EXEC=2, ET_DYN=3)")
if e_type == 2:
    struct.pack_into("<H", data, 16, 3)
    print("  -> Patched to ET_DYN (3)")

# Walk program headers to find PT_TLS and patch p_align.
# ELF32 (armeabi-v7a) and ELF64 use different header layouts.
is64 = data[4] == 2
if is64:
    e_phoff = struct.unpack_from("<Q", data, 32)[0]
    e_phentsize = struct.unpack_from("<H", data, 54)[0]
    e_phnum = struct.unpack_from("<H", data, 56)[0]
    align_off = 48
    align_fmt = "<Q"
else:
    e_phoff = struct.unpack_from("<I", data, 28)[0]
    e_phentsize = struct.unpack_from("<H", data, 42)[0]
    e_phnum = struct.unpack_from("<H", data, 44)[0]
    align_off = 28
    align_fmt = "<I"
PT_TLS = 7
MIN_TLS_ALIGN = 64
for i in range(e_phnum):
    off = e_phoff + i * e_phentsize
    p_type = struct.unpack_from("<I", data, off)[0]
    if p_type == PT_TLS:
        p_align = struct.unpack_from(align_fmt, data, off + align_off)[0]
        if p_align < MIN_TLS_ALIGN:
            struct.pack_into(align_fmt, data, off + align_off, MIN_TLS_ALIGN)
            print(f"  -> Patched PT_TLS p_align: {p_align} -> {MIN_TLS_ALIGN}")
        break

with open(path, "wb") as f:
    f.write(data)
print("  ELF patching complete.")
PYEOF
}
for ABI_SUFFIX in "${ABI_SUFFIXES[@]}"; do
    case "$ABI_SUFFIX" in
        arm64_v8a)   ABI_DIR="arm64-v8a" ;;
        armeabi_v7a) ABI_DIR="armeabi-v7a" ;;
    esac
    patch_tun2socks "app/src/native/$ABI_DIR/tun2socks_$ABI_SUFFIX"
done

# Build
if [ "$BUILD_TYPE" = "release" ]; then
    echo "Building release APK..."
    ./gradlew assembleRelease --no-daemon -Pabi="$ABI"
    APK_DIR="app/build/outputs/apk/release"
    APK_NAME="app-release.apk"
else
    echo "Building debug APK..."
    ./gradlew assembleDebug --no-daemon -Pabi="$ABI"
    APK_DIR="app/build/outputs/apk/debug"
    APK_NAME="app-debug.apk"
fi

APK_PATH="$APK_DIR/$APK_NAME"
# Keep a per-ABI copy outside the variant output dir: AGP wipes $APK_DIR on every
# assemble, so a copy inside it is deleted by the next variant's build.
ABI_APK_DIR="$APK_DIR/../abi/$ABI"
mkdir -p "$ABI_APK_DIR"
ABI_APK_PATH="$ABI_APK_DIR/${APK_NAME%.apk}-$ABI.apk"
if [ -f "$APK_PATH" ]; then
    cp -f "$APK_PATH" "$ABI_APK_PATH"
fi

if [ -f "$APK_PATH" ]; then
    SIZE=$(du -h "$APK_PATH" | cut -f1)
    echo ""
    echo "========================================="
    echo " BUILD SUCCESSFUL"
    echo " APK: $APK_PATH ($SIZE)"
    echo " ABI copy: $ABI_APK_PATH"
    echo "========================================="
    echo ""
    echo "To install on a connected device:"
    echo "  adb install $APK_PATH"
else
    echo "ERROR: APK not found at $APK_PATH"
    exit 1
fi
