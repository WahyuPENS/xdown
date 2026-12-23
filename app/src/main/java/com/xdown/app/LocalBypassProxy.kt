package com.xdown.app

import android.net.Uri
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection

object LocalBypassProxy {

    private data class CachedIp(val ip: String, val expiresAt: Long)

    private val ipv4Regex = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
    private val dnsCache = ConcurrentHashMap<String, CachedIp>()
    private val executor = Executors.newCachedThreadPool()

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var running = false
    @Volatile var port: Int = -1
        private set

    @Synchronized
    fun ensureStarted(): Int {
        if (running && port > 0 && serverSocket?.isClosed == false) return port
        return try {
            val srv = ServerSocket(0, 128, InetAddress.getByName("127.0.0.1"))
            serverSocket = srv
            port = srv.localPort
            running = true
            executor.execute { acceptLoop(srv) }
            port
        } catch (_: Exception) {
            -1
        }
    }

    @Synchronized
    fun stop() {
        running = false
        port = -1
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
    }

    private fun acceptLoop(srv: ServerSocket) {
        while (running && !srv.isClosed) {
            try {
                val client = srv.accept()
                executor.execute { handleClient(client) }
            } catch (_: Exception) {
                if (!running) break
            }
        }
    }

    private fun handleClient(client: Socket) {
        try {
            client.soTimeout = 15000
            client.tcpNoDelay = true
            client.keepAlive = true
            val clientIn = client.getInputStream()
            val clientOut = client.getOutputStream()

            val headerBytes = readHttpHeaders(clientIn) ?: return
            val headerText = String(headerBytes, Charsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            val requestLine = lines.firstOrNull()?.trim() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 3) return

            val method = parts[0].uppercase()
            val target = parts[1]
            val httpVer = parts[2]

            if (method == "CONNECT") {
                handleConnect(client, clientIn, clientOut, target)
            } else {
                handlePlainHttp(client, clientIn, clientOut, method, target, httpVer, lines.drop(1))
            }
        } catch (_: Exception) {
        } finally {
            try { client.close() } catch (_: Exception) {}
        }
    }

    private fun handleConnect(client: Socket, clientIn: InputStream, clientOut: OutputStream, authority: String) {
        val lastColon = authority.lastIndexOf(':')
        val host = if (lastColon > 0) authority.substring(0, lastColon).trim('[', ']') else authority
        val targetPort = if (lastColon > 0) authority.substring(lastColon + 1).toIntOrNull() ?: 443 else 443

        val isLoopback = host.equals("localhost", true) || host == "127.0.0.1" || host == "::1"
        val resolvedIp = if (isLoopback) "127.0.0.1" else resolveDoH(host)
        val remote = Socket()
        try {
            remote.tcpNoDelay = true
            remote.keepAlive = true
            remote.connect(InetSocketAddress(resolvedIp, targetPort), 15000)

            client.soTimeout = 0
            remote.soTimeout = 0

            clientOut.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            clientOut.flush()

            val remoteIn = remote.getInputStream()
            val remoteOut = remote.getOutputStream()

            val downlink = executor.submit {
                pipeRaw(remoteIn, clientOut)
                try { client.shutdownOutput() } catch (_: Exception) {}
            }

            if (!isLoopback) {
                forwardFirstTlsRecordWithSniSplit(clientIn, remoteOut, host)
            }
            pipeRaw(clientIn, remoteOut)
            try { remote.shutdownOutput() } catch (_: Exception) {}

            try { downlink.get() } catch (_: Exception) {}
        } finally {
            try { remote.close() } catch (_: Exception) {}
        }
    }

    private fun forwardFirstTlsRecordWithSniSplit(input: InputStream, output: OutputStream, sniHost: String) {
        try {
            val header = ByteArray(5)
            val hdrRead = readExact(input, header, 0, 5)
            if (hdrRead <= 0) return
            if (hdrRead < 5) {
                output.write(header, 0, hdrRead)
                output.flush()
                return
            }

            val contentType = header[0].toInt() and 0xFF
            val verMajor = header[1].toInt() and 0xFF
            val verMinor = header[2].toInt() and 0xFF
            val recLen = ((header[3].toInt() and 0xFF) shl 8) or (header[4].toInt() and 0xFF)

            if (contentType != 0x16 || verMajor != 0x03 || recLen < 12 || recLen > 16384) {
                output.write(header, 0, 5)
                output.flush()
                return
            }

            val payload = ByteArray(recLen)
            val bodyRead = readExact(input, payload, 0, recLen)
            if (bodyRead < recLen) {
                output.write(header, 0, 5)
                if (bodyRead > 0) output.write(payload, 0, bodyRead)
                output.flush()
                return
            }

            val sniBytes = sniHost.lowercase().toByteArray(Charsets.US_ASCII)
            val sniIdx = if (sniBytes.size >= 3) indexOfAsciiIgnoreCase(payload, sniBytes) else -1

            val cuts = ArrayList<Int>(4)
            cuts.add(0)
            if (sniIdx > 0 && sniIdx + sniBytes.size < recLen) {
                val c1 = sniIdx + 1
                val c2 = sniIdx + (sniBytes.size / 2).coerceAtLeast(2)
                if (c1 in 1 until recLen) cuts.add(c1)
                if (c2 in (c1 + 1) until recLen) cuts.add(c2)
            } else {
                cuts.add(2)
            }
            cuts.add(recLen)

            for (i in 0 until cuts.size - 1) {
                val start = cuts[i]
                val end = cuts[i + 1]
                val chunkLen = end - start
                if (chunkLen <= 0) continue

                val rec = ByteArray(5 + chunkLen)
                rec[0] = 0x16.toByte()
                rec[1] = verMajor.toByte()
                rec[2] = verMinor.toByte()
                rec[3] = ((chunkLen shr 8) and 0xFF).toByte()
                rec[4] = (chunkLen and 0xFF).toByte()
                System.arraycopy(payload, start, rec, 5, chunkLen)

                output.write(rec)
                output.flush()
                if (i < cuts.size - 2) {
                    try { Thread.sleep(1) } catch (_: InterruptedException) {}
                }
            }
        } catch (_: Exception) {}
    }

    private fun readExact(input: InputStream, buf: ByteArray, offset: Int, length: Int): Int {
        var total = 0
        while (total < length) {
            val n = input.read(buf, offset + total, length - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    private fun indexOfAsciiIgnoreCase(haystack: ByteArray, needleLower: ByteArray): Int {
        val limit = haystack.size - needleLower.size
        if (limit < 0) return -1
        outer@ for (i in 0..limit) {
            for (j in needleLower.indices) {
                var b = haystack[i + j].toInt() and 0xFF
                if (b in 'A'.code..'Z'.code) b += 32
                if (b != (needleLower[j].toInt() and 0xFF)) continue@outer
            }
            return i
        }
        return -1
    }

    private fun handlePlainHttp(
        client: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
        method: String,
        rawUrl: String,
        httpVer: String,
        headerLines: List<String>
    ) {
        val uri = Uri.parse(rawUrl)
        val host = uri.host ?: return
        val targetPort = if (uri.port > 0) uri.port else 80
        val path = buildString {
            append(uri.encodedPath?.ifEmpty { "/" } ?: "/")
            if (!uri.encodedQuery.isNullOrEmpty()) {
                append("?")
                append(uri.encodedQuery)
            }
        }

        val isLoopback = host.equals("localhost", true) || host == "127.0.0.1"
        val resolvedIp = if (isLoopback) "127.0.0.1" else resolveDoH(host)
        val remote = Socket()
        try {
            remote.tcpNoDelay = true
            remote.keepAlive = true
            remote.connect(InetSocketAddress(resolvedIp, targetPort), 15000)
            client.soTimeout = 0
            remote.soTimeout = 0

            val remoteOut = remote.getOutputStream()
            val sb = StringBuilder()
            sb.append("$method $path $httpVer\r\n")
            var hasHost = false
            for (line in headerLines) {
                if (line.isBlank()) continue
                val lower = line.lowercase()
                if (lower.startsWith("proxy-connection:") || lower.startsWith("proxy-authorization:")) continue
                if (lower.startsWith("host:")) hasHost = true
                sb.append(line).append("\r\n")
            }
            if (!hasHost) {
                val hostHeader = if (targetPort == 80) host else "$host:$targetPort"
                sb.append("Host: $hostHeader\r\n")
            }
            sb.append("Connection: close\r\n\r\n")

            remoteOut.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
            remoteOut.flush()

            val remoteIn = remote.getInputStream()
            val uplink = executor.submit {
                pipeRaw(clientIn, remoteOut)
                try { remote.shutdownOutput() } catch (_: Exception) {}
            }
            pipeRaw(remoteIn, clientOut)
            try { client.shutdownOutput() } catch (_: Exception) {}
            uplink.cancel(true)
        } finally {
            try { remote.close() } catch (_: Exception) {}
        }
    }

    private fun pipeRaw(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(16384)
        try {
            while (true) {
                val n = input.read(buffer)
                if (n <= 0) break
                output.write(buffer, 0, n)
                output.flush()
            }
        } catch (_: Exception) {}
    }

    private fun readHttpHeaders(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        var state = 0
        while (out.size() < 65536) {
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

    private fun resolveDoH(host: String): String {
        if (ipv4Regex.matches(host) || host.contains(':')) return host

        val now = System.currentTimeMillis()
        val cached = dnsCache[host]
        if (cached != null && cached.expiresAt > now) return cached.ip

        val encoded = URLEncoder.encode(host, "UTF-8")
        val endpoints = listOf(
            "https://1.1.1.1/dns-query?name=$encoded&type=A",
            "https://1.0.0.1/dns-query?name=$encoded&type=A",
            "https://8.8.8.8/resolve?name=$encoded&type=A"
        )

        for (endpoint in endpoints) {
            val ip = queryDoHEndpoint(endpoint)
            if (!ip.isNullOrBlank()) {
                dnsCache[host] = CachedIp(ip, now + 300_000L)
                return ip
            }
        }

        return try {
            InetAddress.getByName(host).hostAddress ?: host
        } catch (_: Exception) {
            host
        }
    }

    private fun queryDoHEndpoint(urlStr: String): String? {
        var conn: HttpsURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection(Proxy.NO_PROXY) as HttpsURLConnection).apply {
                connectTimeout = 4500
                readTimeout = 4500
                setRequestProperty("Accept", "application/dns-json")
                setRequestProperty("User-Agent", "xdown/2.0")
            }
            if (conn.responseCode != 200) return null
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val answers = JSONObject(body).optJSONArray("Answer") ?: return null
            for (i in 0 until answers.length()) {
                val obj = answers.getJSONObject(i)
                if (obj.optInt("type") == 1) {
                    val data = obj.optString("data")
                    if (ipv4Regex.matches(data)) return data
                }
            }
            null
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
