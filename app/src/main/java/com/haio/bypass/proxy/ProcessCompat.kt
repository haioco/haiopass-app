package com.haio.bypass.proxy

import android.os.Build

/**
 * API 24-safe helpers around [Process].
 *
 * [Process.waitFor] with a timeout, [Process.isAlive] and [Process.destroyForcibly]
 * are all API 26+. Calling them on Android 7 throws [NoSuchMethodError], which is an
 * [Error] and therefore slips past `catch (e: Exception)`, killing the VPN service
 * process (seen on API 24 as "FATAL EXCEPTION: DefaultDispatcher-worker" right after
 * the native core exits). Always go through this object.
 */
internal object ProcessCompat {

    /** @return true if the process exited within [timeoutMs]. */
    fun waitFor(process: Process, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            if (!zombie(process)) return true
            if (System.currentTimeMillis() >= deadline) return false
            try {
                Thread.sleep(POLL_INTERVAL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return !zombie(process)
            }
        }
    }

    /** @return true if the process was already gone (never started). */
    fun isAlive(process: Process): Boolean = zombie(process)

    /**
     * SIGTERM, wait up to [graceMs], then SIGKILL when the platform allows it.
     * On API 24 SIGKILL is unavailable; the bundled cores exit on SIGTERM.
     */
    fun destroy(process: Process, graceMs: Long = 2_000) {
        try {
            process.destroy()
        } catch (_: Throwable) {
        }
        if (waitFor(process, graceMs)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                process.destroyForcibly()
            } catch (_: Throwable) {
            }
            waitFor(process, graceMs)
        }
    }

    /** [exitValue] throws [IllegalThreadStateException] while the process runs. */
    private fun zombie(process: Process): Boolean = try {
        process.exitValue()
        false
    } catch (_: IllegalThreadStateException) {
        true
    } catch (_: Throwable) {
        false
    }

    private const val POLL_INTERVAL_MS = 50L
}
