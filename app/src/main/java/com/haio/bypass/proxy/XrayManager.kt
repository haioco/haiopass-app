package com.haio.bypass.proxy

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.haio.bypass.BuildConfig
import kotlinx.coroutines.*
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.nio.ByteBuffer

class XrayManager(private val context: Context, private val vpnService: VpnService) : ProxyCore {

    private var xrayProcess: Process? = null
    private var tun2SocksProcess: Process? = null
    private var watchdogJob: Job? = null
    private var protectionJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var xrayPid: Int? = null
    private var tun2SocksPid: Int? = null
    private var intentionalStop = false
    private var currentSocksPort: Int = 10808

    // The work directory is versioned on purpose: the extractors below reuse
    // a cached binary when its SIZE matches the asset, and a rebuilt core can
    // keep the exact same byte size while its content changes (tun_wrapper
    // was 1,900,838 B in both 4.0.6 and 4.0.7 with different content), so an
    // in-place update silently kept running the old binary — ticket
    // 00722866 stayed broken on 4.0.7 for exactly this reason. A new
    // versionCode means a fresh directory and a fresh extraction.
    private val workDirName = "xray_v${BuildConfig.VERSION_CODE}"
    private val workDir: File by lazy {
        File(context.codeCacheDir, workDirName).also { dir ->
            dir.mkdirs()
            runCatching {
                context.codeCacheDir.listFiles()?.forEach { sibling ->
                    if (sibling.isDirectory && sibling.name.startsWith("xray") &&
                        sibling.name != workDirName
                    ) {
                        sibling.deleteRecursively()
                    }
                }
            }
        }
    }
    private val configFile: File by lazy { File(workDir, "config.json") }

    override suspend fun start(configJson: String, socksPort: Int): Boolean {
        stop()
        return startXray(configJson, socksPort, manageWatchdog = true)
    }

    /**
     * Restarts only Xray and keeps tun2socks/the TUN interface alive. This is
     * used to apply a new routing config (for example a bypass-list change)
     * without dropping the user's VPN connection.
     */
    override suspend fun reload(configJson: String, socksPort: Int): Boolean {
        if (tun2SocksProcess == null) {
            return start(configJson, socksPort)
        }
        stopXrayOnly()
        return startXray(configJson, socksPort, manageWatchdog = true)
    }

    private suspend fun startXray(
        configJson: String,
        socksPort: Int,
        manageWatchdog: Boolean
    ): Boolean {
        currentSocksPort = socksPort
        intentionalStop = false
        configFile.writeText(configJson)
        if (Log.isLoggable(TAG, Log.DEBUG)) {
            // The generated config contains the trojan password; never dump
            // it, even in debug builds.
            Log.d(TAG, "xray config generated (${configJson.length} bytes)")
        }

        val binary = extractBinary() ?: run {
            Log.e(TAG, "xray binary extraction failed")
            return false
        }

        return try {
            val linkerPath = NativeAbi.linkerPath()
            val command = mutableListOf(
                linkerPath,
                binary.absolutePath,
                "run",
                "-c",
                configFile.absolutePath
            )

            Log.i(TAG, "Starting xray: ${command.joinToString(" ")}")
            val pb = ProcessBuilder(command)
            pb.directory(workDir)
            pb.redirectErrorStream(true)

            val process = pb.start()
            xrayProcess = process
            protectProcessSockets(process)
            Log.i(TAG, "xray socket protection started")

            scope.launch {
                try {
                    val reader = BufferedReader(InputStreamReader(process.inputStream))
                    reader.forEachLine { line ->
                        Log.d(TAG, "[xray] $line")
                    }
                } catch (_: Exception) {}
            }

            // Wait until the SOCKS inbound is actually accepting connections
            // instead of sleeping a fixed 5 seconds. This removes a large chunk
            // of connection latency while still catching config errors early.
            val ready = waitForSocksPort(socksPort, SOCKS_READY_TIMEOUT_MS)

            if (!ready || !isXrayRunning()) {
                val exitCode = try { xrayProcess?.exitValue() } catch (_: Exception) { -1 }
                Log.e(TAG, "xray exited with code $exitCode")
                killXrayProcessOnly()
                return false
            }

            if (manageWatchdog) startWatchdog()
            Log.i(TAG, "xray started successfully")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start xray", e)
            killXrayProcessOnly()
            false
        }
    }

    private fun killXrayProcessOnly() {
        killProcess(xrayProcess)
        xrayProcess = null
        xrayPid = null
    }

    private fun stopXrayOnly() {
        intentionalStop = true
        watchdogJob?.cancel()
        watchdogJob = null
        protectionJob?.cancel()
        protectionJob = null
        killXrayProcessOnly()
        Log.i(TAG, "xray stopped")
    }

    override fun stop() {
        stopXrayOnly()
        killProcess(tun2SocksProcess)
        tun2SocksProcess = null
        tun2SocksPid = null
        Log.i(TAG, "xray and tun2socks stopped")
    }

    private fun killProcess(process: Process?) {
        if (process == null) return
        ProcessCompat.destroy(process)
    }

    override fun isRunning(): Boolean {
        return isXrayRunning() && (tun2SocksProcess == null || isTun2SocksRunning())
    }

    private suspend fun waitForSocksPort(port: Int, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!isXrayRunning()) return false
            try {
                java.net.Socket().use { socket ->
                    socket.connect(java.net.InetSocketAddress("127.0.0.1", port), 100)
                    return true
                }
            } catch (_: Exception) {
                delay(50)
            }
        }
        return false
    }

    private fun isXrayRunning(): Boolean {
        return try {
            xrayProcess?.exitValue()
            false
        } catch (_: IllegalThreadStateException) {
            true
        }
    }

    private fun startWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            while (isActive) {
                delay(WATCHDOG_INTERVAL)
                if (intentionalStop) break
                if (!isXrayRunning()) {
                    Log.w(TAG, "xray died, restarting...")
                    xrayProcess = null
                    delay(1000)
                    if (!intentionalStop) {
                        val config = configFile.readText()
                        // Restart Xray in place. Calling start() here would stop
                        // tun2socks and cancel this watchdog job from inside
                        // itself, leaving the VPN dead after a single crash.
                        startXray(config, currentSocksPort, manageWatchdog = false)
                    }
                }
            }
        }
    }

    private fun extractBinary(): File? {
        val assetName = NativeAbi.asset("xray")
        val targetFile = File(workDir, "xray")

        val expectedSize = try {
            context.assets.openFd(assetName).use { it.length }
        } catch (_: Exception) { 0L }
        if (targetFile.exists() && targetFile.length() == expectedSize) {
            Log.d(TAG, "Binary already exists at ${targetFile.absolutePath}")
            return targetFile
        }

        Log.i(TAG, "Extracting binary: $assetName")
        return try {
            context.assets.open(assetName).use { input ->
                targetFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }

            Log.d(TAG, "Binary written, size: ${targetFile.length()}")
            targetFile.setExecutable(true, false)
            targetFile.setReadable(true, false)
            Log.d(TAG, "Binary permissions set: exe=${targetFile.canExecute()}")
            targetFile
        } catch (e: Exception) {
            Log.e(TAG, "Failed to extract binary: $assetName", e)
            null
        }
    }

    override suspend fun startTun2Socks(tunFd: Int, socksPort: Int): Boolean {
        preProtectXraySockets()

        val wrapper = extractWrapperBinary() ?: run {
            Log.e(TAG, "tun_wrapper binary extraction failed")
            return false
        }

        val tun2socks = extractTun2SocksBinary() ?: run {
            Log.e(TAG, "tun2socks binary extraction failed")
            return false
        }

        return try {
            val socketName = "haio_tun_fd_socket"
            val serverSocket = LocalServerSocket(socketName)
            Log.i(TAG, "Created server socket: $socketName")

            val linkerPath = NativeAbi.linkerPath()
            val command = mutableListOf(
                linkerPath,
                wrapper.absolutePath,
                socketName,
                tun2socks.absolutePath,
                "--device", "fd://3",
                "--proxy", "socks5://127.0.0.1:$socksPort",
                "--mtu", "1420"
            )
            Log.i(TAG, "Starting tun2socks via wrapper: ${command.joinToString(" ")}")

            val pb = ProcessBuilder(command)
            pb.directory(workDir)
            pb.redirectErrorStream(true)

            tun2SocksProcess = pb.start()

            scope.launch {
                try {
                    val reader = BufferedReader(InputStreamReader(tun2SocksProcess!!.inputStream))
                    reader.forEachLine { line ->
                        Log.d(TAG, "[tun2socks] $line")
                    }
                } catch (_: Exception) {}
            }

            val clientSocket = withTimeoutOrNull(8_000) {
                var socket: LocalSocket? = null
                while (socket == null && isTun2SocksRunning()) {
                    try {
                        socket = serverSocket.accept()
                    } catch (_: Exception) {
                        delay(50)
                    }
                }
                socket
            }
            if (clientSocket == null) {
                Log.e(TAG, "tun2socks wrapper did not connect to server socket")
                try { serverSocket.close() } catch (_: Exception) {}
                try { tun2SocksProcess?.destroy() } catch (_: Exception) {}
                tun2SocksProcess = null
                return false
            }

            sendFdOverSocket(clientSocket, tunFd)
            clientSocket.close()
            serverSocket.close()

            val deadline = System.currentTimeMillis() + TUN2SOCKS_START_GRACE_MS
            while (System.currentTimeMillis() < deadline) {
                if (!isTun2SocksRunning()) break
                delay(100)
            }
            if (!isTun2SocksRunning()) {
                val exitCode = try { tun2SocksProcess?.exitValue() } catch (_: Exception) { -1 }
                Log.e(TAG, "tun2socks exited with code $exitCode")
                tun2SocksProcess = null
                return false
            }
            Log.i(TAG, "tun2socks started successfully")
            protectTun2SocksSockets(tun2SocksProcess!!)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start tun2socks", e)
            false
        }
    }

    private fun isTun2SocksRunning(): Boolean {
        return try {
            tun2SocksProcess?.exitValue()
            false
        } catch (_: IllegalThreadStateException) {
            true
        }
    }

    private fun sendFdOverSocket(socket: LocalSocket, fd: Int) {
        // LocalSocket implements SCM_RIGHTS on every supported Android API.
        // ParcelFileDescriptor.fromFd duplicates the TUN fd so this method does
        // not take ownership of the service's original descriptor.
        ParcelFileDescriptor.fromFd(fd).use { duplicate ->
            socket.setFileDescriptorsForSend(arrayOf(duplicate.fileDescriptor))
            socket.outputStream.write(0)
            socket.outputStream.flush()
            socket.setFileDescriptorsForSend(null)
        }
        Log.d(TAG, "Sent TUN fd=$fd via Unix socket")
    }

    private fun extractWrapperBinary(): File? {
        val assetName = NativeAbi.asset("tun_wrapper")
        val targetFile = File(workDir, "tun_wrapper")

        val expectedSize = try {
            context.assets.openFd(assetName).use { it.length }
        } catch (_: Exception) { 0L }
        if (targetFile.exists() && targetFile.length() == expectedSize) {
            Log.d(TAG, "Wrapper already exists at ${targetFile.absolutePath}")
            return targetFile
        }

        Log.i(TAG, "Extracting wrapper: $assetName")
        return try {
            context.assets.open(assetName).use { input ->
                targetFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }

            targetFile.setExecutable(true, false)
            targetFile.setReadable(true, false)
            Log.d(TAG, "Wrapper permissions set: exe=${targetFile.canExecute()}")
            targetFile
        } catch (e: Exception) {
            Log.e(TAG, "Failed to extract wrapper: $assetName", e)
            null
        }
    }

    private fun extractTun2SocksBinary(): File? {
        val assetName = NativeAbi.asset("tun2socks")
        val targetFile = File(workDir, "tun2socks")

        val expectedSize = try {
            context.assets.openFd(assetName).use { it.length }
        } catch (_: Exception) { 0L }
        if (targetFile.exists() && targetFile.length() == expectedSize) {
            return targetFile
        }

        Log.i(TAG, "Extracting tun2socks binary: $assetName")
        return try {
            context.assets.open(assetName).use { input ->
                targetFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }

            targetFile.setExecutable(true, false)
            targetFile.setReadable(true, false)
            Log.d(TAG, "tun2socks permissions set: exe=${targetFile.canExecute()}")
            targetFile
        } catch (e: Exception) {
            Log.e(TAG, "Failed to extract tun2socks binary: $assetName", e)
            null
        }
    }

    private fun protectProcessSockets(process: Process) {
        protectionJob?.cancel()
        try {
            val pid = ProcessUtils.getPid(process)
            xrayPid = pid
            Log.i(TAG, "xray pid=$pid, starting socket protection")
            startProtectionLoop()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get xray PID", e)
        }
    }

    private fun protectTun2SocksSockets(process: Process) {
        try {
            val pid = ProcessUtils.getPid(process)
            tun2SocksPid = pid
            Log.i(TAG, "tun2socks pid=$pid, adding to socket protection")
            startProtectionLoop()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get tun2socks PID", e)
        }
    }

    private fun startProtectionLoop() {
        protectionJob?.cancel()
        protectionJob = scope.launch {
            var fastCycles = 60
            while (isActive) {
                try {
                    xrayPid?.let { protectAllProcessSockets(it) }
                    tun2SocksPid?.let { protectAllProcessSockets(it) }
                } catch (e: Exception) {
                    Log.w(TAG, "Protection loop error", e)
                }
                if (fastCycles > 0) {
                    fastCycles--
                    delay(200)
                } else {
                    delay(1000)
                }
            }
        }
    }

    private fun preProtectXraySockets() {
        val pid = getXrayPid() ?: return
        Log.i(TAG, "Pre-protecting Xray sockets before tun2socks start...")
        Log.i(TAG, "PID=$pid, checking /proc/$pid/fd exists=${File("/proc/$pid/fd").exists()}")
        val fdDir = File("/proc/$pid/fd")
        val allFds = fdDir.listFiles()
        Log.i(TAG, "Total fds in /proc/$pid/fd: ${allFds?.size ?: "null"}")
        allFds?.take(10)?.forEach { f ->
            try {
                Log.d(TAG, "  fd ${f.name} -> ${Os.readlink(f.absolutePath)}")
            } catch (e: Exception) {
                Log.d(TAG, "  fd ${f.name} -> readlink error: ${e.message}")
            }
        }
        for (i in 0..20) {
            val count = protectAllProcessSocketsSync(pid)
            if (i == 0 || i == 20 || count > 0) {
                Log.d(TAG, "Protection burst pass $i: $count sockets protected")
            }
            Thread.sleep(5)
        }
        Log.i(TAG, "Socket protection burst complete")
    }

    private fun getXrayPid(): Int? {
        val process = xrayProcess ?: return null
        return try {
            ProcessUtils.getPid(process)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to get Xray PID", e)
            null
        }
    }

    private fun protectAllProcessSocketsSync(pid: Int): Int {
        val fdDir = File("/proc/$pid/fd")
        val fds = fdDir.listFiles() ?: run {
            Log.w(TAG, "Cannot list /proc/$pid/fd — null")
            return 0
        }
        var count = 0

        for (fdEntry in fds) {
            val fdPath = fdEntry.absolutePath
            try {
                val target = Os.readlink(fdPath)
                if (target != null && target.startsWith("socket:[")) {
                    val dupFd = Os.open(fdPath, OsConstants.O_RDONLY, 0)
                    val intFd = ProcessUtils.getFdInt(dupFd)
                    val result = vpnService.protect(intFd)
                    Os.close(dupFd)
                    count++
                    if (count <= 2) {
                        Log.d(TAG, "Protected socket fd=$intFd (from $fdPath) result=$result")
                    }
                }
            } catch (e: Exception) {
                if (count == 0 && fds.indexOf(fdEntry) < 8) {
                    Log.d(TAG, "fd[${fdEntry.name}] protect error: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
        }
        return count
    }

    private fun protectAllProcessSockets(pid: Int) {
        val fdDir = File("/proc/$pid/fd")
        val fds = fdDir.listFiles() ?: return

        for (fdEntry in fds) {
            val fdPath = fdEntry.absolutePath

            try {
                val target = Os.readlink(fdPath)
                if (target != null && target.startsWith("socket:[")) {
                    val dupFd = Os.open(fdPath, OsConstants.O_RDONLY, 0)
                    val intFd = ProcessUtils.getFdInt(dupFd)
                    vpnService.protect(intFd)
                    Os.close(dupFd)
                }
            } catch (_: Exception) {}
        }
    }


    companion object {
        private const val TAG = "XrayManager"
        private val WATCHDOG_INTERVAL = 10_000L
        private const val SOCKS_READY_TIMEOUT_MS = 3_000L
        private const val TUN2SOCKS_START_GRACE_MS = 1_200L
    }
}
