package com.haio.bypass.config

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppConfigTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Test
    fun `config stored before appliedAccountId existed still decodes`() {
        val raw = """
            {"enabled":true,"trojanUrl":"trojan://key@host:443","socksPort":10808,
             "cachedDomains":[],"lastFetchTime":0,"autostart":false,"core":"xray"}
        """.trimIndent()

        val config = json.decodeFromString<AppConfig>(raw)

        assertEquals("trojan://key@host:443", config.trojanUrl)
        assertNull(config.appliedAccountId)
    }

    @Test
    fun `appliedAccountId round-trips with the credential`() {
        val stored = AppConfig(trojanUrl = "trojan://key@host:443", appliedAccountId = "account-1")

        val restored = json.decodeFromString<AppConfig>(json.encodeToString(AppConfig.serializer(), stored))

        assertEquals("trojan://key@host:443", restored.trojanUrl)
        assertEquals("account-1", restored.appliedAccountId)
    }

    @Test
    fun `manual config clears the applied account`() {
        val gate = AppConfig(trojanUrl = "trojan://key@host:443", appliedAccountId = "account-1")

        val manual = gate.copy(trojanUrl = "trojan://other@host:443", appliedAccountId = null)

        assertNull(manual.appliedAccountId)
    }
}
