package com.haio.bypass.ui.viewmodel

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CredentialMatchesTest {

    private val remote = "trojan://new-key@tahrim.example.com:443?sni=tahrim.example.com"

    @Test
    fun `matching stored key is accepted`() {
        assertTrue(credentialMatches(storedPassword = "new-key", remoteTrojanUrl = remote))
    }

    @Test
    fun `expired key still in the config does not match the active plan`() {
        assertFalse(credentialMatches(storedPassword = "old-key", remoteTrojanUrl = remote))
    }

    @Test
    fun `missing or unparsable remote url never matches`() {
        assertFalse(credentialMatches("key", null))
        assertFalse(credentialMatches("key", ""))
        assertFalse(credentialMatches("key", "not-a-trojan-link"))
        assertFalse(credentialMatches(null, remote))
    }
}
