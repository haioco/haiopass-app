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
 * The legacy variant ships `armeabi_v7a` assets for 32-bit Android 7 devices;
 * the default variant ships `arm64_v8a`.
 */
internal object NativeAbi {

    /**
     * Suffix of the cores packaged in THIS APK, not of the device: the binaries
     * are assets, so Android installs either variant on any device. Selecting by
     * device would look for assets the APK does not contain when the wrong
     * variant is sideloaded.
     */
    val assetSuffix: String =
        if (BuildConfig.NATIVE_ABI == "armeabi-v7a") "armeabi_v7a" else "arm64_v8a"

    val is64Bit: Boolean = assetSuffix == "arm64_v8a"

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

    /** False when this APK's cores cannot run on the device (wrong variant installed). */
    val isSupportedDevice: Boolean =
        supports(if (is64Bit) "arm64-v8a" else "armeabi-v7a")

    private fun supports(abi: String): Boolean =
        Build.SUPPORTED_ABIS?.contains(abi) == true

    private fun firstExisting(vararg candidates: String): String =
        candidates.firstOrNull { File(it).exists() } ?: candidates.last()
}
