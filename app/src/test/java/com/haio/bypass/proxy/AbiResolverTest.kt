package com.haio.bypass.proxy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AbiResolverTest {

    @Test
    fun `universal prefers arm64 when device supports it`() {
        assertEquals(
            AbiResolver.SUFFIX_ARM64,
            AbiResolver.resolveAssetSuffix("universal", listOf("arm64-v8a", "armeabi-v7a"))
        )
    }

    @Test
    fun `universal uses armv7 on 32-bit-only firmware`() {
        assertEquals(
            AbiResolver.SUFFIX_ARMV7,
            AbiResolver.resolveAssetSuffix("universal", listOf("armeabi-v7a", "armeabi"))
        )
    }

    @Test
    fun `universal rejects non-ARM devices`() {
        assertNull(
            AbiResolver.resolveAssetSuffix("universal", listOf("x86_64", "x86"))
        )
    }

    @Test
    fun `universal rejects empty abi list`() {
        assertNull(AbiResolver.resolveAssetSuffix("universal", emptyList()))
    }

    @Test
    fun `arm64 apk requires arm64 support`() {
        assertEquals(
            AbiResolver.SUFFIX_ARM64,
            AbiResolver.resolveAssetSuffix("arm64-v8a", listOf("arm64-v8a", "armeabi-v7a"))
        )
        assertNull(
            AbiResolver.resolveAssetSuffix("arm64-v8a", listOf("armeabi-v7a"))
        )
    }

    @Test
    fun `armv7 apk requires armeabi-v7a support`() {
        assertEquals(
            AbiResolver.SUFFIX_ARMV7,
            AbiResolver.resolveAssetSuffix("armeabi-v7a", listOf("arm64-v8a", "armeabi-v7a"))
        )
        assertNull(
            AbiResolver.resolveAssetSuffix("armeabi-v7a", listOf("arm64-v8a"))
        )
    }

    @Test
    fun `default suffix matches packaged abi`() {
        assertEquals(AbiResolver.SUFFIX_ARM64, AbiResolver.defaultAssetSuffix("universal"))
        assertEquals(AbiResolver.SUFFIX_ARM64, AbiResolver.defaultAssetSuffix("arm64-v8a"))
        assertEquals(AbiResolver.SUFFIX_ARMV7, AbiResolver.defaultAssetSuffix("armeabi-v7a"))
    }
}
