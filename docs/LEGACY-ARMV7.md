# Legacy 32-bit (armeabi-v7a) + Android 7 build

The default APK is arm64-only and requires Android 8.0 (API 26). Devices such as
the **Samsung Galaxy A5 2016 (SM-A510F, a5xelte)** ship a 32-bit userspace and
stop at Android 7.0 (API 24), so they cannot run it. This document covers the
second, 32-bit variant.

## What differs from the default build

| Item | Default | Legacy |
|------|---------|--------|
| Gradle property | _(none)_ | `-Pabi=armeabi-v7a` |
| `minSdk` | 24 (same APK) | 24 (same APK) |
| Native cores (assets) | `*_arm64_v8a` | `*_armeabi_v7a` |
| `BuildConfig.NATIVE_ABI` | `arm64-v8a` | `armeabi-v7a` |
| Dynamic linker used by `tun_wrapper` | `linker64` | `/system/bin/linker` |

`minSdk` was lowered to 24 for both variants (core library desugaring covers
`java.time`, `ContextCompat.startForegroundService` covers API < 26, and
`android.util.Base64` replaced `java.util.Base64`), so a 64-bit Android 7 device
can also use the default APK.

The cores are **assets, not JNI libraries**, so the wrong variant still installs;
`NativeAbi` therefore selects the suffix from `BuildConfig.NATIVE_ABI` (the APK's
own ABIs) and not from `Build.SUPPORTED_ABIS`.

## Building

```bash
./build.sh release armeabi-v7a    # legacy APK  -> app/build/outputs/apk/release/app-release-armeabi-v7a.apk
./build.sh release               # default APK  -> .../app-release-arm64-v8a.apk
```

`build.sh` also selects `app/src/native/<abi>` for the tun2socks ELF pre-patch
(ELF32 and ELF64 program headers are both handled).

Both APKs share `applicationId=com.haio.bypass`; the device gets whichever is
sideloaded. Publish them as two assets on the same GitHub release.

## Core provenance (armv7)

| Binary | Bytes | SHA-256 |
|--------|-------|---------|
| `xray_armeabi_v7a` | 35,922,484 | `0f2d5e808be9260e8af702c3a651e1bc9b56ffa2dfe2bbba5b4c75be21a3cb9c` |
| `tun2socks_armeabi_v7a` | 12,426,244 | `71ca92eec616dcf3c32240eacd1fe06c76ab87c68b4351ccbe3652303186580c` |
| `tun_wrapper_armeabi_v7a` | 1,646,328 | `95979ce107cc8b6c53563382772884dbce9d10d591bdcc4fdf1ba210ef2f30a1` |
| `sing_box_armeabi_v7a` | 76,847,276 | `92cc0d09897af31e574a17057ba73efdb6626241d876572acb8af2ea552f0ce4` |

The xray and tun2socks builds use the same sources as the shipped arm64 cores:
xray **v26.3.27** (identified by its `go version -m` dependency fingerprint:
`xtls/reality 9234c772ba8f`, `apernet/quic-go db4786c7`) and tun2socks commit
`dda1b1058db8` (pseudo-version `v2.0.0-20260702150440`).

Build recipe (NDK r26d, Go 1.26+):

```bash
CC=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/armv7a-linux-androideabi24-clang
export GOOS=android GOARCH=arm GOARM=7 CGO_ENABLED=1 CC

# xray
git clone --depth 1 --branch v26.3.27 https://github.com/XTLS/Xray-core
(cd Xray-core && go build -trimpath -gcflags=all=-l=4 \
   -ldflags="-s -w -buildid=" -o ../xray_armeabi_v7a ./main)

# tun2socks
git clone https://github.com/xjasonlyu/tun2socks
(cd tun2socks && git checkout dda1b1058db8 && \
   go build -trimpath -ldflags="-s -w -buildid=" -o ../tun2socks_armeabi_v7a ./)

# sing-box: official release, no local build needed
curl -L -o sb.tgz \
  https://github.com/SagerNet/sing-box/releases/download/v1.14.4/sing-box-1.14.4-android-arm.tar.gz
tar xzf sb.tgz && cp sing-box-1.14.4-android-arm/sing-box sing_box_armeabi_v7a

# tun_wrapper: uses getLinkerPath() (runtime.GOARCH aware) since 4.0.2
(cd tun_wrapper && go build -trimpath -ldflags="-s -w" -o tun_wrapper_armeabi_v7a .)
```

Android's Go port requires external (cgo) linking for `GOARCH=arm`, hence
`CGO_ENABLED=1` plus an NDK clang wrapper. `GOOS=android GOARCH=arm64` keeps
building with `CGO_ENABLED=0`.

## Testing limits on the Haio Android Cloud

Cloud devices are **x86_64** emulators (QEMU2 cannot run ARM guests on x86_64
hosts). On an API 24 cloud device the legacy APK can therefore verify install,
Compose UI, VpnService start/stop, foreground notification, desugaring and
service lifecycle — but the ARM cores themselves fail with
`exec format error`. Full tunnel verification needs the physical phone.

## 4.0.2 verification note

Gate run on a **local** Android 7.0 (API 24) x86_64 emulator (the same
`haio/android-emulator:api24` image the cloud fleet uses; the cloud device
`and7` on this image failed to boot and timed out, so the image was run locally
with KVM). App `4.0.2` (`versionCode 15`, `minSdk 24`),
APK SHA-256 `f6a15be2b56630b34f487b7e2dee0702ab5882ca70463a08e06fc15120e8c67d`.

Verified on API 24:

- `adb install -r` succeeds and `dumpsys package` reports `minSdk=24 versionCode=15`
- cold start, welcome screen, guest path, config save and main screen render
- `VpnService` permission dialog, TUN interface establishment (`fd=46`) and the
  foreground-service notification
- per-ABI asset selection (`xray_armeabi_v7a`, 35,922,484 bytes) and linker
  selection (`/system/bin/linker`)
- proxy start failure is handled cleanly: `Proxy failed to start: xray failed to
  start`, UI returns to «قطع شده», process stays alive

First run on API 24 exposed a **real crash**, now fixed: `XrayManager.killProcess`
and `SingBoxManager.killProcess` used `Process.waitFor(long, TimeUnit)` and
`destroyForcibly()`, both API 26+. On API 24 that is `NoSuchMethodError` (an
`Error`, not an `Exception`), so it escaped the service's `catch (Exception)`
and killed the process. Both now use `ProcessCompat` (polling `exitValue()`,
`destroyForcibly()` only on API 26+), and `HaioVpnService.safeTeardown()` wraps
the failure path in `Throwable` handlers.

The native cores cannot execute on an x86_64 host, so this gate proves the
Android-7 compatibility surface, not the tunnel. Physical A5 2016 (or any
32-bit ARM API 24 device) verification of an actual connection is still
required before announcing support.
