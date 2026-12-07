package com.haio.bypass.proxy

import com.haio.bypass.config.TrojanConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class XrayConfigGenerator {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun generateConfig(
        socksPort: Int,
        trojanConfig: TrojanConfig,
        bypassDomains: List<String>,
        directDomains: List<String> = emptyList(),
        udpAllow: List<String> = emptyList()
    ): String {
        val directSet = directDomains.toSet()
        val domainRules = bypassDomains
            .filterNot { directSet.contains(it) }
            .map { "domain:$it" }
        val directRules = directDomains.map { "domain:$it" }
        val udpRules = buildUdpRules(udpAllow)
        // Reserved benchmarking range (RFC 2544) previously used by FakeDNS.
        // Never routable on the real internet, so stale cached fake IPs from
        // older app versions are dropped instead of leaking to the tunnel.
        val legacyFakeIpPool = "198.18.0.0/15"

        val config = buildJsonObject {
            put("log", buildJsonObject {
                put("loglevel", JsonPrimitive("warning"))
            })

            put("inbounds", buildJsonArray {
                add(buildJsonObject {
                    put("tag", JsonPrimitive("socks-in"))
                    put("port", JsonPrimitive(socksPort))
                    put("listen", JsonPrimitive("127.0.0.1"))
                    put("protocol", JsonPrimitive("socks"))
                    put("settings", buildJsonObject {
                        put("udp", JsonPrimitive(true))
                        put("auth", JsonPrimitive("noauth"))
                    })
                    put("sniffing", buildJsonObject {
                        put("enabled", JsonPrimitive(true))
                        // Sniffing supplies the real hostname to routing and to the
                        // trojan outbound (TLS SNI / HTTP Host / QUIC); that hostname is
                        // what the server-side domain whitelist evaluates. FakeDNS is
                        // deliberately NOT used: its mapping lives only inside the core
                        // process, so apps holding cached fake IPs after a config reload
                        // (hourly refresh) connected to bare 198.18.x addresses and were
                        // rejected by the server.
                        put("destOverride", buildJsonArray {
                            add(JsonPrimitive("http"))
                            add(JsonPrimitive("tls"))
                            add(JsonPrimitive("quic"))
                        })
                        put("metadataOnly", JsonPrimitive(false))
                    })
                })
            })

            put("outbounds", buildJsonArray {
                add(buildJsonObject {
                    put("tag", JsonPrimitive("proxy"))
                    put("protocol", JsonPrimitive("trojan"))
                    put("settings", buildJsonObject {
                        put("servers", buildJsonArray {
                            add(buildJsonObject {
                                put("address", JsonPrimitive(trojanConfig.server))
                                put("port", JsonPrimitive(trojanConfig.port))
                                put("password", JsonPrimitive(trojanConfig.password))
                            })
                        })
                    })
                    put("streamSettings", buildJsonObject {
                        put("network", JsonPrimitive("tcp"))
                        put("security", JsonPrimitive("tls"))
                        put("tlsSettings", buildJsonObject {
                            put("serverName", JsonPrimitive(trojanConfig.sni))
                            put("alpn", buildJsonArray {
                                add(JsonPrimitive("h2"))
                                add(JsonPrimitive("http/1.1"))
                            })
                            put("fingerprint", JsonPrimitive("chrome"))
                        })
                    })
                })
                add(buildJsonObject {
                    put("tag", JsonPrimitive("direct"))
                    put("protocol", JsonPrimitive("freedom"))
                    put("settings", buildJsonObject {
                        put("domainStrategy", JsonPrimitive("UseIPv4"))
                    })
                })
                add(buildJsonObject {
                    put("tag", JsonPrimitive("block"))
                    put("protocol", JsonPrimitive("blackhole"))
                })
                // DNS outbound: lets routing send app DNS queries into the dns module,
                // which resolves them through the real resolver below (8.8.8.8), so
                // apps always receive real, routable IPs.
                add(buildJsonObject {
                    put("tag", JsonPrimitive("dns-out"))
                    put("protocol", JsonPrimitive("dns"))
                })
            })

            // DNS: every name resolves through the real recursive resolver. Whitelisted
            // domains still get tunnelled because sniffing reports the hostname to the
            // domain rules; non-whitelisted domains resolve to real IPs and stay direct.
            put("dns", buildJsonObject {
                put("queryStrategy", JsonPrimitive("UseIPv4"))
                put("servers", buildJsonArray {
                    add(buildJsonObject {
                        put("address", JsonPrimitive("8.8.8.8"))
                        put("queryStrategy", JsonPrimitive("UseIPv4"))
                    })
                })
            })

            put("routing", buildJsonObject {
                // AsIs: never resolve destinations just to evaluate IP rules.
                // Every rule that needs an IP (stale fake-IP range, udp.txt allow
                // list) already receives one from tun2socks; IPIfNonMatch added
                // a DNS lookup to every non-whitelisted connection.
                put("domainStrategy", JsonPrimitive("AsIs"))
                put("rules", buildJsonArray {
                    // 1) Hijack app plain-DNS queries into the dns module so they are
                    // resolved by the real resolver (8.8.8.8) and never leak as-is.
                    add(buildJsonObject {
                        put("type", JsonPrimitive("field"))
                        put("port", JsonPrimitive(53))
                        put("network", JsonPrimitive("udp,tcp"))
                        put("outboundTag", JsonPrimitive("dns-out"))
                    })
                    // 2) User exclusions always win: these domains (and their
                    // subdomains) connect directly even if they are in the
                    // downloaded bypass list. The rule is placed above the QUIC
                    // block so direct domains may keep using UDP/443.
                    if (directRules.isNotEmpty()) {
                        add(buildJsonObject {
                            put("type", JsonPrimitive("field"))
                            put("domain", buildJsonArray {
                                directRules.forEach { rule -> add(JsonPrimitive(rule)) }
                            })
                            put("outboundTag", JsonPrimitive("direct"))
                        })
                    }
                    // 3) The old FakeDNS range is reserved (RFC 2544) and never routable
                    // on the internet: drop any flow that is still dialing a stale fake
                    // IP from a previous core process. Placed above the UDP allow list
                    // so a stale fake IP can never reach an allowed port.
                    add(buildJsonObject {
                        put("type", JsonPrimitive("field"))
                        put("ip", buildJsonArray { add(JsonPrimitive(legacyFakeIpPool)) })
                        put("outboundTag", JsonPrimitive("block"))
                    })
                    // 4) Explicit UDP destinations from the allow list. Placed
                    // above the QUIC block so an entry that allows UDP/443 wins,
                    // and above the catch-all so listed IP:port pairs are
                    // tunnelled even when the app never resolved a hostname.
                    udpRules.forEach { rule ->
                        add(buildJsonObject {
                            put("type", JsonPrimitive("field"))
                            if (rule.ip != null) {
                                put("ip", buildJsonArray { add(JsonPrimitive(rule.ip)) })
                            }
                            put("port", JsonPrimitive(rule.ports))
                            put("network", JsonPrimitive("udp"))
                            put("outboundTag", JsonPrimitive("proxy"))
                        })
                    }
                    // 5) Drop QUIC (UDP/443) so apps fall back to TCP/TLS, which
                    // works reliably through the trojan-TCP outbound.
                    add(buildJsonObject {
                        put("type", JsonPrimitive("field"))
                        put("port", JsonPrimitive(443))
                        put("network", JsonPrimitive("udp"))
                        put("outboundTag", JsonPrimitive("block"))
                    })
                    // 6) Explicit domain rules -> proxy (covers SNI-visible traffic too).
                    if (domainRules.isNotEmpty()) {
                        add(buildJsonObject {
                            put("type", JsonPrimitive("field"))
                            put("domain", buildJsonArray {
                                domainRules.forEach { rule -> add(JsonPrimitive(rule)) }
                            })
                            put("outboundTag", JsonPrimitive("proxy"))
                        })
                    }
                    // 7) Everything else (non-bypass) goes direct.
                    add(buildJsonObject {
                        put("type", JsonPrimitive("field"))
                        put("network", JsonPrimitive("tcp,udp"))
                        put("outboundTag", JsonPrimitive("direct"))
                    })
                })
            })
        }

        return json.encodeToString(JsonObject.serializer(), config)
    }

    private data class UdpRule(val ip: String?, val ports: String)

    /**
     * Parse "host:ports" allow entries into Xray routing pieces:
     *  - `*:53`                    -> ports only (any destination)
     *  - `1.2.3.0/24:2000-2010`    -> ip + ports
     *  - `[2001:db8::/32]:3074`    -> IPv6 ip + ports
     * Malformed entries are skipped; the server-side policy is the real gate.
     */
    private fun buildUdpRules(entries: List<String>): List<UdpRule> {
        val rules = mutableListOf<UdpRule>()
        for (entry in entries) {
            val trimmed = entry.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val host: String
            val ports: String
            if (trimmed.startsWith("[")) {
                val close = trimmed.indexOf(']')
                if (close <= 1 || close + 1 >= trimmed.length || trimmed[close + 1] != ':') continue
                host = trimmed.substring(1, close)
                ports = trimmed.substring(close + 2)
            } else {
                val split = trimmed.lastIndexOf(':')
                if (split <= 0 || split == trimmed.length - 1) continue
                host = trimmed.substring(0, split)
                ports = trimmed.substring(split + 1)
            }
            if (ports.isBlank()) continue
            rules.add(UdpRule(if (host == "*") null else host, ports))
        }
        return rules
    }
}
