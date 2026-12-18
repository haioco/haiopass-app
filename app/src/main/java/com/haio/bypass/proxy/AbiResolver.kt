package com.haio.bypass.proxy

/**
 * Pure ABI resolution, kept free of Android imports so it can be unit-tested
 * on a plain JVM.
 *
 * The native cores are assets, so an APK installs on any CPU architecture.
 * A universal APK ships both ARM asset sets and chooses the suffix at runtime
 * from the device's supported ABIs; a per-ABI APK only accepts its own ABI.
 */
internal object AbiResolver {

    const val PACKAGED_UNIVERSAL = "universal"
    const val ABI_ARM64 = "arm64-v8a"
    const val ABI_ARMV7 = "armeabi-v7a"
    const val SUFFIX_ARM64 = "arm64_v8a"
    const val SUFFIX_ARMV7 = "armeabi_v7a"

    /**
     * Returns the asset suffix to use, or null when the packaged cores cannot
     * run on this device (for example an x86 emulator or a wrong-ABI APK).
     */
    fun resolveAssetSuffix(packagedAbi: String, supportedAbis: List<String>): String? =
        when (packagedAbi) {
            PACKAGED_UNIVERSAL -> when {
                supportedAbis.contains(ABI_ARM64) -> SUFFIX_ARM64
                supportedAbis.contains(ABI_ARMV7) -> SUFFIX_ARMV7
                else -> null
            }
            ABI_ARMV7 -> if (supportedAbis.contains(ABI_ARMV7)) SUFFIX_ARMV7 else null
            else -> if (supportedAbis.contains(ABI_ARM64)) SUFFIX_ARM64 else null
        }

    /** Safe fallback suffix when the device is unsupported and cores must not be extracted. */
    fun defaultAssetSuffix(packagedAbi: String): String =
        if (packagedAbi == ABI_ARMV7) SUFFIX_ARMV7 else SUFFIX_ARM64
}
