package com.haio.bypass.proxy

import android.os.Build
import com.haio.bypass.BuildConfig
import java.io.File

/**
 * ABI-specific naming for the exec'd cores.
 *
 * xray, sing-box, tun2socks and tun_wrapper are not JNI libraries: they are
 * shipped as assets, extracted into the app's code cache and executed. Android
 * therefore does not filter them per ABI, so the app has to pick the matching
 * asset and the matching dynamic linker itself.
 *
 * The default universal APK ships both `arm64_v8a` and `armeabi_v7a` asset sets
 * and selects at runtime from `Build.SUPPORTED_ABIS` (64-bit preferred, 32-bit
 * for 32-bit-only firmware). Per-ABI APKs are still available for smaller
 * builds; they only accept their own ABI.
 */
internal object NativeAbi {

    val unsupportedMessage = "این نسخه با پردازندهٔ گوشی سازگار نیست؛ نسخهٔ مناسب را نصب کنید"

    private val supportedAbis: List<String> =
        Build.SUPPORTED_ABIS?.toList().orEmpty()

    private val resolvedSuffix: String? =
        AbiResolver.resolveAssetSuffix(BuildConfig.NATIVE_ABI, supportedAbis)

    val assetSuffix: String =
        resolvedSuffix ?: AbiResolver.defaultAssetSuffix(BuildConfig.NATIVE_ABI)

    val is64Bit: Boolean = assetSuffix == AbiResolver.SUFFIX_ARM64

    fun asset(baseName: String): String = "${baseName}_$assetSuffix"

    /**
     * The linker must match the binary, not the device: a 32-bit core needs
     * `/system/bin/linker` even when the phone itself is 64-bit capable.
     */
    fun linkerPath(): String = if (is64Bit) {
        firstExisting("/apex/com.android.runtime/bin/linker64", "/system/bin/linker64")
    } else {
        firstExisting("/system/bin/linker")
    }

    /** False when no packaged core can run on this device (wrong variant or non-ARM CPU). */
    val isSupportedDevice: Boolean = resolvedSuffix != null

    private fun firstExisting(vararg candidates: String): String =
        candidates.firstOrNull { File(it).exists() } ?: candidates.last()
}
