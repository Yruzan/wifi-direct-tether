package com.wifidirecttether

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Server HTTP & HTTPS (CONNECT) Proxy performa tinggi untuk meneruskan koneksi dari HP B.
 * - Menggunakan CachedThreadPool (tidak mentok di batas 64 thread Dispatchers.IO).
 * - Mengaktifkan TCP_NODELAY untuk memangkas latency/lag.
 * - Menggunakan half-close (shutdownOutput) agar koneksi tidak menggantung.
 */
class HttpProxyServer(
    private val port: Int = 8080,
    private val onLog: (String) -> Unit
) {
    @Volatile
    private var running = false
    private var serverSocket: ServerSocket? = null
    private var executor: ExecutorService? = null

    fun start() {
        if (running) return
        running = true

        val pool = Executors.newCachedThreadPool()
        executor = pool

        val server = ServerSocket()
        server.reuseAddress = true
        server.bind(InetSocketAddress("0.0.0.0", port), 128)
        serverSocket = server
        onLog("Proxy aktif di port $port")

        pool.execute {
            while (running && !server.isClosed) {
                try {
                    val client = server.accept()
                    if (!isAllowedClient(client.inetAddress)) {
                        try {
                            client.close()
                        } catch (_: Exception) {
                        }
                        continue
                    }
                    pool.execute { handleClient(client) }
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        }
    }

    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        executor?.shutdownNow()
        executor = null
        onLog("Proxy dihentikan.")
    }

    private fun handleClient(client: Socket) {
        client.use { clientSocket ->
            try {
                clientSocket.tcpNoDelay = true
                clientSocket.soTimeout = 60_000

                val clientIn = clientSocket.getInputStream()
                val clientOut = clientSocket.getOutputStream()

                val headerBytes = readHttpHeader(clientIn) ?: return
                val headerText = String(headerBytes, Charsets.ISO_8859_1)
                val lines = headerText.split("\r\n").filter { it.isNotEmpty() }
                if (lines.isEmpty()) return

                val requestLine = lines[0].split(" ")
                if (requestLine.size < 3) return

                val method = requestLine[0].uppercase()
                val target = requestLine[1]
                val version = requestLine[2]

                if (method == "CONNECT") {
                    handleConnect(target, clientSocket, clientIn, clientOut)
                } else {
                    handleHttp(method, target, version, lines.drop(1), clientSocket, clientIn, clientOut)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun handleConnect(
        target: String,
        clientSocket: Socket,
        clientIn: InputStream,
        clientOut: OutputStream
    ) {
        val lastColon = target.lastIndexOf(':')
        val host: String
        val targetPort: Int
        if (lastColon > 0 && (!target.startsWith("[") || target.indexOf(']') < lastColon)) {
            host = target.substring(0, lastColon).removeSurrounding("[", "]")
            targetPort = target.substring(lastColon + 1).toIntOrNull() ?: 443
        } else {
            host = target.removeSurrounding("[", "]")
            targetPort = 443
        }

        try {
            val safeTarget = resolveSafeTarget(host, targetPort)
            Socket().use { upstream ->
                upstream.tcpNoDelay = true
                upstream.soTimeout = 60_000
                upstream.connect(safeTarget, 15_000)

                clientOut.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                clientOut.flush()

                relayBidirectional(clientSocket, clientIn, clientOut, upstream)
            }
        } catch (_: SecurityException) {
            try {
                clientOut.write("HTTP/1.1 403 Forbidden\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                clientOut.flush()
            } catch (_: Exception) {
            }
        } catch (_: Exception) {
            try {
                clientOut.write("HTTP/1.1 502 Bad Gateway\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                clientOut.flush()
            } catch (_: Exception) {
            }
        }
    }

    private fun handleHttp(
        method: String,
        rawUrl: String,
        version: String,
        headers: List<String>,
        clientSocket: Socket,
        clientIn: InputStream,
        clientOut: OutputStream
    ) {
        val uri = try {
            URI(rawUrl)
        } catch (_: Exception) {
            null
        }

        val hostHeader = headers.firstOrNull { it.startsWith("Host:", ignoreCase = true) }
            ?.substringAfter(":")?.trim()

        val host = uri?.host ?: hostHeader?.substringBefore(":") ?: return
        val targetPort = when {
            uri != null && uri.port != -1 -> uri.port
            hostHeader?.contains(":") == true -> hostHeader.substringAfter(":").toIntOrNull() ?: 80
            else -> 80
        }

        val path = buildString {
            val rawPath = uri?.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
            append(rawPath)
            if (!uri?.rawQuery.isNullOrEmpty()) {
                append("?").append(uri!!.rawQuery)
            }
        }

        val filteredHeaders = headers.filterNot {
            it.startsWith("Proxy-Connection:", ignoreCase = true) ||
                it.startsWith("Connection:", ignoreCase = true)
        }

        val rebuiltRequest = buildString {
            append("$method $path $version\r\n")
            filteredHeaders.forEach { append("$it\r\n") }
            append("Connection: close\r\n")
            append("\r\n")
        }

        try {
            val safeTarget = resolveSafeTarget(host, targetPort)
            Socket().use { upstream ->
                upstream.tcpNoDelay = true
                upstream.soTimeout = 60_000
                upstream.connect(safeTarget, 15_000)

                val upOut = upstream.getOutputStream()
                upOut.write(rebuiltRequest.toByteArray(Charsets.ISO_8859_1))
                upOut.flush()

                relayBidirectional(clientSocket, clientIn, clientOut, upstream)
            }
        } catch (_: SecurityException) {
            try {
                clientOut.write("HTTP/1.1 403 Forbidden\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                clientOut.flush()
            } catch (_: Exception) {
            }
        } catch (_: Exception) {
            try {
                clientOut.write("HTTP/1.1 502 Bad Gateway\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                clientOut.flush()
            } catch (_: Exception) {
            }
        }
    }

    private fun relayBidirectional(
        clientSocket: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
        upstream: Socket
    ) {
        val pool = executor ?: return
        val upIn = upstream.getInputStream()
        val upOut = upstream.getOutputStream()

        val clientToUp = pool.submit {
            copyStream(clientIn, upOut)
            try {
                if (!upstream.isClosed) upstream.shutdownOutput()
            } catch (_: Exception) {
            }
        }

        copyStream(upIn, clientOut)
        try {
            if (!clientSocket.isClosed) clientSocket.shutdownOutput()
        } catch (_: Exception) {
        }

        try {
            clientToUp.get()
        } catch (_: Exception) {
        }
    }

    private fun copyStream(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(32 * 1024)
        try {
            while (running) {
                val read = input.read(buffer)
                if (read == -1) break
                output.write(buffer, 0, read)
            }
        } catch (_: Exception) {
        }
    }

    private fun readHttpHeader(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream(512)
        var state = 0
        while (out.size() < 32 * 1024) {
            val b = input.read()
            if (b == -1) return null
            out.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> return out.toByteArray()
                b == '\r'.code -> 1
                else -> 0
            }
        }
        return null
    }

    private fun isAllowedClient(address: InetAddress?): Boolean {
        if (address == null) return false
        if (address.isLoopbackAddress) return true
        if (address is Inet4Address) {
            val b = address.address
            val o1 = b[0].toInt() and 0xFF
            val o2 = b[1].toInt() and 0xFF
            val o3 = b[2].toInt() and 0xFF
            if (o1 == 192 && o2 == 168 && o3 == 49) return true
        }
        return false
    }

    private fun resolveSafeTarget(host: String, targetPort: Int): InetSocketAddress {
        if (targetPort !in 1..65535) throw SecurityException("Invalid port")
        val addresses = InetAddress.getAllByName(host)
        val safe = addresses.firstOrNull { addr -> !isBlockedTarget(addr) }
            ?: throw SecurityException("Blocked target address")
        return InetSocketAddress(safe, targetPort)
    }

    private fun isBlockedTarget(addr: InetAddress): Boolean {
        if (addr.isLoopbackAddress ||
            addr.isAnyLocalAddress ||
            addr.isLinkLocalAddress ||
            addr.isMulticastAddress
        ) {
            return true
        }
        if (addr is Inet4Address) {
            val b = addr.address
            val o1 = b[0].toInt() and 0xFF
            val o2 = b[1].toInt() and 0xFF
            val o3 = b[2].toInt() and 0xFF
            val o4 = b[3].toInt() and 0xFF
            if (o1 == 192 && o2 == 168 && o3 == 49 && o4 == 1) return true
        }
        return false
    }
}
