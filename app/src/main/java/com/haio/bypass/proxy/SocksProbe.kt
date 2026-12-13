package com.haio.bypass.proxy

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Minimal SOCKS5 (no-auth) CONNECT client, used to prove that the local Xray /
 * sing-box inbound can open a destination through the trojan outbound.
 *
 * It has no Android dependencies on purpose, so it can be unit tested on a
 * plain JVM.
 */
internal object SocksProbe {

    data class SocksResult(val socket: Socket?, val error: String)

    /**
     * Asks the SOCKS inbound listening on `127.0.0.1:[socksPort]` to connect to
     * [host]:[port]. On success the returned socket is already inside the
     * tunnel and the caller owns (and must close) it.
     */
    fun connect(
        socksPort: Int,
        host: String,
        port: Int,
        connectTimeoutMs: Int,
        readTimeoutMs: Int
    ): SocksResult {
        var socket: Socket? = null
        var error: String? = null
        try {
            val hostBytes = host.toByteArray(Charsets.US_ASCII)
            if (hostBytes.isEmpty() || hostBytes.size > 255) {
                return SocksResult(null, "invalid probe host: $host")
            }

            socket = Socket()
            socket.connect(InetSocketAddress("127.0.0.1", socksPort), connectTimeoutMs)
            socket.soTimeout = readTimeoutMs
            val out = socket.getOutputStream()
            val input = socket.getInputStream()

            // Greeting: version 5, one method, "no authentication".
            out.write(byteArrayOf(0x05, 0x01, 0x00))
            out.flush()
            val greeting = readExactly(input, 2)
            when {
                greeting[0] != 0x05.toByte() ->
                    error = "socks greeting: unexpected version ${greeting[0]}"
                greeting[1] != 0x00.toByte() ->
                    error = "socks greeting: no acceptable auth method (${greeting[1]})"
            }

            if (error == null) {
                // CONNECT with an ATYP=3 (domain name) request.
                val request = ByteArrayOutputStream()
                request.write(0x05)
                request.write(0x01)
                request.write(0x00)
                request.write(0x03)
                request.write(hostBytes.size)
                request.write(hostBytes)
                request.write((port ushr 8) and 0xFF)
                request.write(port and 0xFF)
                out.write(request.toByteArray())
                out.flush()

                val reply = readExactly(input, 4)
                val code = reply[1].toInt() and 0xFF
                when {
                    reply[0] != 0x05.toByte() ->
                        error = "socks reply: unexpected version ${reply[0]}"
                    code != 0x00 ->
                        error = "socks connect to $host:$port rejected (code $code)"
                    else -> {
                        // Drain the bound address so the stream starts clean.
                        when (reply[3].toInt() and 0xFF) {
                            0x01 -> readExactly(input, 4 + 2)
                            0x04 -> readExactly(input, 16 + 2)
                            0x03 -> {
                                val length = readExactly(input, 1)[0].toInt() and 0xFF
                                readExactly(input, length + 2)
                            }
                            else -> error = "socks reply: unknown address type ${reply[3]}"
                        }
                    }
                }
            }
        } catch (e: Exception) {
            error = "socks probe to $host:$port failed: ${e.message ?: e::class.java.simpleName}"
        }

        val failure = error
        if (failure != null) {
            closeQuietly(socket)
            return SocksResult(null, failure)
        }
        return SocksResult(socket, "")
    }

    private fun readExactly(input: InputStream, count: Int): ByteArray {
        val buffer = ByteArray(count)
        var read = 0
        while (read < count) {
            val current = input.read(buffer, read, count - read)
            if (current < 0) throw IllegalStateException("socks stream closed after $read of $count bytes")
            read += current
        }
        return buffer
    }

    private fun closeQuietly(socket: Socket?) {
        try {
            socket?.close()
        } catch (_: Exception) {
            // Already closed or never connected.
        }
    }
}
