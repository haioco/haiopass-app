package com.haio.bypass.proxy

import com.google.gson.JsonParser
import com.haio.bypass.config.TrojanConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class XrayConfigGeneratorTest {

    private val generator = XrayConfigGenerator()

    private fun generate(
        direct: List<String> = listOf("direct.example"),
        bypass: List<String> = listOf("blocked.example", "domain:already.example"),
        udp: List<String> = listOf("*:53", "1.2.3.0/24:2000-2010")
    ): String = generator.generateConfig(
        socksPort = 10808,
        trojanConfig = TrojanConfig(
            password = "secret-password",
            server = "tahrim.haiocloud.com",
            port = 443,
            sni = "tahrim.haiocloud.com"
        ),
        bypassDomains = bypass,
        directDomains = direct,
        udpAllow = udp
    )

    private fun rulesOf(raw: String) = JsonParser.parseString(raw).asJsonObject
        .getAsJsonObject("routing")
        .getAsJsonArray("rules")
        .map { it.asJsonObject }

    @Test
    fun `fakedns is fully removed so apps get real ip addresses`() {
        val root = JsonParser.parseString(generate()).asJsonObject
        assertFalse("fakedns module must not be configured", root.has("fakedns"))

        val servers = root.getAsJsonObject("dns").getAsJsonArray("servers")
        assertEquals(1, servers.size())
        assertEquals("8.8.8.8", servers[0].asJsonObject.get("address").asString)

        val destOverride = root.getAsJsonArray("inbounds")[0].asJsonObject
            .getAsJsonObject("sniffing")
            .getAsJsonArray("destOverride")
            .map { it.asString }
        assertEquals(listOf("http", "tls", "quic"), destOverride)
    }

    @Test
    fun `stale fake ip range is blocked before udp allow rules`() {
        val rules = rulesOf(generate())
        val fakeIndex = rules.indexOfFirst { rule ->
            rule.getAsJsonArray("ip")?.any { it.asString == "198.18.0.0/15" } == true
        }
        assertTrue("fake-ip range must have its own rule", fakeIndex >= 0)
        assertEquals("block", rules[fakeIndex].get("outboundTag").asString)

        val firstUdpProxy = rules.indexOfFirst { rule ->
            rule.get("network")?.asString == "udp" &&
                rule.get("outboundTag")?.asString == "proxy"
        }
        assertTrue(firstUdpProxy > fakeIndex)
    }

    @Test
    fun `udp allow entries become proxy rules with ip and port range`() {
        val rules = rulesOf(generate())
        assertTrue(
            rules.any { rule ->
                rule.get("outboundTag").asString == "proxy" &&
                    rule.get("network")?.asString == "udp" &&
                    rule.get("port")?.asString == "53"
            }
        )
        assertTrue(
            rules.any { rule ->
                rule.get("outboundTag").asString == "proxy" &&
                    rule.get("network")?.asString == "udp" &&
                    rule.get("port")?.asString == "2000-2010" &&
                    rule.getAsJsonArray("ip")?.any { it.asString == "1.2.3.0/24" } == true
            }
        )
    }

    @Test
    fun `dns is hijacked and everything else goes direct`() {
        val rules = rulesOf(generate())
        assertTrue(
            rules.any { rule ->
                rule.get("port")?.asString == "53" &&
                    rule.get("outboundTag")?.asString == "dns-out"
            }
        )
        assertEquals("direct", rules.last().get("outboundTag").asString)
    }

    @Test
    fun `direct domains win over the bypass list`() {
        val rules = rulesOf(
            generate(direct = listOf("shared.example"), bypass = listOf("shared.example"))
        )
        val directRule = rules.first { it.get("outboundTag").asString == "direct" && it.has("domain") }
        assertTrue(directRule.getAsJsonArray("domain").any { it.asString == "domain:shared.example" })
        val proxyDomains = rules
            .filter { it.get("outboundTag")?.asString == "proxy" }
            .flatMap { rule -> rule.getAsJsonArray("domain")?.map { it.asString } ?: emptyList() }
        assertFalse(proxyDomains.contains("domain:shared.example"))
    }

    @Test
    fun `empty lists still produce a valid minimal config`() {
        val root = JsonParser.parseString(
            generate(direct = emptyList(), bypass = emptyList(), udp = emptyList())
        ).asJsonObject
        assertEquals(4, root.getAsJsonArray("outbounds").size())
        val rules = rulesOf(
            generate(direct = emptyList(), bypass = emptyList(), udp = emptyList())
        )
        // DNS hijack, fake-ip block (no domains to match), QUIC block, catch-all.
        assertEquals(4, rules.size)
    }
}
