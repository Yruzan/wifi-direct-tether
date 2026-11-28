package com.wifidirecttether

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI

/**
 * Server HTTP & HTTPS (CONNECT) Proxy ringan untuk meneruskan koneksi dari HP B.
 */
class HttpProxyServer(
    private val port: Int = 8080,
    private val onLog: (String) -> Unit
) {
    private var serverSocket: ServerSocket? = null
    private var scope: CoroutineScope? = null
    private var acceptJob: Job? = null

    fun start() {
        if (serverSocket != null) return
        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = newScope

        val server = ServerSocket()
        server.reuseAddress = true
        server.bind(InetSocketAddress("0.0.0.0", port))
        serverSocket = server
        onLog("Proxy aktif di port $port")

        acceptJob = newScope.launch {
            while (isActive && !server.isClosed) {
                try {
                    val client = server.accept()
                    launch { handleClient(client) }
                } catch (_: Exception) {
                    break
                }
            }
        }
    }

    fun stop() {
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        acceptJob?.cancel()
        acceptJob = null
        scope?.cancel()
        scope = null
        onLog("Proxy dihentikan.")
    }

    private fun handleClient(client: Socket) {
        client.use { clientSocket ->
            clientSocket.soTimeout = 60_000
            val clientIn = clientSocket.getInputStream()
            val clientOut = clientSocket.getOutputStream()

            val headerBytes = readHttpHeader(clientIn) ?: return
            val headerText = headerBytes.toString(Charsets.ISO_8859_1)
            val lines = headerText.split("\r\n").filter { it.isNotEmpty() }
            if (lines.isEmpty()) return

            val requestLine = lines[0].split(" ")
            if (requestLine.size < 3) return

            val method = requestLine[0].uppercase()
            val target = requestLine[1]
            val version = requestLine[2]

            if (method == "CONNECT") {
                handleConnect(target, clientIn, clientOut)
            } else {
                handleHttp(method, target, version, lines.drop(1), clientIn, clientOut)
            }
        }
    }

    private fun handleConnect(target: String, clientIn: InputStream, clientOut: OutputStream) {
        val parts = target.split(":")
        val host = parts[0]
        val targetPort = parts.getOrNull(1)?.toIntOrNull() ?: 443

        try {
            Socket().use { upstream ->
                upstream.connect(InetSocketAddress(host, targetPort), 15_000)
                clientOut.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                clientOut.flush()
                relayBidirectional(clientIn, clientOut, upstream.getInputStream(), upstream.getOutputStream())
            }
        } catch (_: Exception) {
            try {
                clientOut.write("HTTP/1.1 502 Bad Gateway\r\n\r\n".toByteArray())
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
            it.startsWith("Proxy-Connection:", ignoreCase = true)
        }

        val rebuiltRequest = buildString {
            append("$method $path $version\r\n")
            filteredHeaders.forEach { append("$it\r\n") }
            append("\r\n")
        }

        try {
            Socket().use { upstream ->
                upstream.connect(InetSocketAddress(host, targetPort), 15_000)
                val upOut = upstream.getOutputStream()
                upOut.write(rebuiltRequest.toByteArray(Charsets.ISO_8859_1))
                upOut.flush()
                relayBidirectional(clientIn, clientOut, upstream.getInputStream(), upOut)
            }
        } catch (_: Exception) {
            try {
                clientOut.write("HTTP/1.1 502 Bad Gateway\r\n\r\n".toByteArray())
                clientOut.flush()
            } catch (_: Exception) {
            }
        }
    }

    private fun relayBidirectional(
        clientIn: InputStream,
        clientOut: OutputStream,
        upIn: InputStream,
        upOut: OutputStream
    ) {
        val t1 = Thread {
            copyStream(clientIn, upOut)
        }
        t1.start()
        copyStream(upIn, clientOut)
        try {
            t1.join(1_000)
        } catch (_: InterruptedException) {
        }
    }

    private fun copyStream(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(16 * 1024)
        try {
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                output.write(buffer, 0, read)
                output.flush()
            }
        } catch (_: Exception) {
        }
    }

    private fun readHttpHeader(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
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
}
