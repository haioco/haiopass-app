package com.haio.bypass.proxy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The tunnel probe replaced a direct TLS handshake that used to disconnect a
 * healthy tunnel, so its wire protocol is worth pinning down.
 */
class SocksProbeTest {

    @Test
    fun `connects to the requested host and returns a tunnelled socket`() {
        ServerSocket(0).use { server ->
            val seen = StringBuilder()
            val finished = CountDownLatch(1)

            val handler = Thread {
                server.accept().use { client ->
                    val input = client.getInputStream()
                    val out = client.getOutputStream()

                    val greeting = readExactly(input, 3)
                    seen.append("greeting=")
                        .append(greeting.joinToString(",") { (it.toInt() and 0xFF).toString() })
                        .append(';')
                    out.write(byteArrayOf(0x05, 0x00))
                    out.flush()

                    val header = readExactly(input, 5)
                    seen.append("cmd=").append(header[1].toInt() and 0xFF)
                        .append(",atyp=").append(header[3].toInt() and 0xFF).append(';')
                    val hostLength = header[4].toInt() and 0xFF
                    val host = String(readExactly(input, hostLength), Charsets.US_ASCII)
                    val portBytes = readExactly(input, 2)
                    val port = ((portBytes[0].toInt() and 0xFF) shl 8) or (portBytes[1].toInt() and 0xFF)
                    seen.append("target=").append(host).append(':').append(port)

                    out.write(
                        byteArrayOf(
                            0x05, 0x00, 0x00, 0x01,
                            127, 0, 0, 1,
                            0x1F, 0x90.toByte()
                        )
                    )
                    out.flush()
                    // Keep the stream open until the probe has read the reply.
                    Thread.sleep(200)
                }
                finished.countDown()
            }
            handler.isDaemon = true
            handler.start()

            val result = SocksProbe.connect(
                socksPort = server.localPort,
                host = "chat.openai.com",
                port = 443,
                connectTimeoutMs = 2_000,
                readTimeoutMs = 2_000
            )

            assertNotNull("expected a tunnelled socket, got ${result.error}", result.socket)
            assertEquals("", result.error)
            result.socket?.close()

            assertTrue("server never finished", finished.await(5, TimeUnit.SECONDS))
            assertEquals(
                "greeting=5,1,0;cmd=1,atyp=3;target=chat.openai.com:443",
                seen.toString()
            )
        }
    }

    @Test
    fun `reports a rejected connect without leaking a socket`() {
        ServerSocket(0).use { server ->
            val handler = Thread {
                server.accept().use { client ->
                    val input = client.getInputStream()
                    val out = client.getOutputStream()
                    readExactly(input, 3)
                    out.write(byteArrayOf(0x05, 0x00))
                    out.flush()
                    readExactly(input, 5 + "blocked.example.com".length + 2)
                    // 0x02 = connection not allowed by ruleset
                    out.write(byteArrayOf(0x05, 0x02, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
                    out.flush()
                    Thread.sleep(200)
                }
            }
            handler.isDaemon = true
            handler.start()

            val result = SocksProbe.connect(
                socksPort = server.localPort,
                host = "blocked.example.com",
                port = 443,
                connectTimeoutMs = 2_000,
                readTimeoutMs = 2_000
            )

            assertNull(result.socket)
            assertTrue(
                "unexpected error: ${result.error}",
                result.error.contains("rejected (code 2)")
            )
        }
    }

    @Test
    fun `fails cleanly when the socks inbound is not listening`() {
        val closedPort = ServerSocket(0).use { it.localPort }

        val result = SocksProbe.connect(
            socksPort = closedPort,
            host = "chat.openai.com",
            port = 443,
            connectTimeoutMs = 1_000,
            readTimeoutMs = 1_000
        )

        assertNull(result.socket)
        assertTrue("unexpected error: ${result.error}", result.error.contains("chat.openai.com:443"))
    }

    private fun readExactly(input: InputStream, count: Int): ByteArray {
        val buffer = ByteArray(count)
        var read = 0
        while (read < count) {
            val current = input.read(buffer, read, count - read)
            if (current < 0) throw IllegalStateException("stream closed")
            read += current
        }
        return buffer
    }
}
