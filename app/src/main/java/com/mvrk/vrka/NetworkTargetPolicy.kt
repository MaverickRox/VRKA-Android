package com.mvrk.vrka

import okhttp3.Dns
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal data class ValidatedNetworkTarget(
    val url: String,
    val scheme: String,
    val host: String,
    val port: Int,
    val pinnedAddresses: List<InetAddress>,
)

/**
 * Central network egress policy enforced across OkHttp transports, Browser Fallback candidate
 * discovery/probes, and yt-dlp's loopback CONNECT/HTTP egress proxy (`SEC-02`, `SEC-14`).
 *
 * Blocks private, loopback, link-local/metadata, CGNAT, ULA, multicast, broadcast, unspecified,
 * IPv4-mapped private IPv6, forbidden local suffixes, and mixed public/private DNS answers by default,
 * while pinning the validated resolved address(es) to prevent DNS rebinding.
 */
internal object NetworkTargetPolicy {
    private val FORBIDDEN_HOST_SUFFIXES = listOf(
        ".localhost",
        ".local",
        ".internal",
        ".home.arpa",
        ".localdomain",
        ".lan",
        ".home",
        ".corp",
        ".intranet",
        ".arpa",
    )

    private val DECIMAL_OR_HEX_INT_HOST = Regex("""^(?:0x[0-9a-f]+|\d+)$""", RegexOption.IGNORE_CASE)
    private val OCTAL_DOTTED_HOST = Regex("""^(?:0[0-7]+\.|0\.)+\d+$""")

    fun validateUrlSyntax(
        rawUrl: String,
        allowLoopback: Boolean = false,
        allowedPrivateHosts: Set<String> = emptySet(),
    ): URI {
        val trimmed = rawUrl.trim()
        if (!CustomCommandPolicy.isHttpUrl(trimmed)) {
            throw SecurityException("Blocked non-HTTP(S) or malformed target URL.")
        }
        val uri = runCatching { URI(trimmed) }.getOrNull()
            ?: throw SecurityException("Malformed target URL.")
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme !in setOf("http", "https") || uri.rawUserInfo != null) {
            throw SecurityException("Blocked unsupported URL scheme or embedded credentials.")
        }
        val rawHost = uri.host?.trim()?.lowercase(Locale.ROOT)?.removePrefix("[")?.removeSuffix("]")
            ?: throw SecurityException("Target URL is missing a hostname.")

        validateHostnameOrLiteralSyntax(rawHost, allowLoopback, allowedPrivateHosts)
        return uri
    }

    internal fun validateHostnameOrLiteralSyntax(
        hostInput: String,
        allowLoopback: Boolean = false,
        allowedPrivateHosts: Set<String> = emptySet(),
    ) {
        val host = hostInput.trim().lowercase(Locale.ROOT).removePrefix("[").removeSuffix("]")
        if (host.isBlank()) throw SecurityException("Blocked empty host.")
        if ('%' in host) throw SecurityException("Blocked zone-scoped IPv6 literal.")
        if (host == "localhost" && !allowLoopback && host !in allowedPrivateHosts) {
            throw SecurityException("Blocked loopback hostname.")
        }
        if (FORBIDDEN_HOST_SUFFIXES.any { host.endsWith(it) || host == it.removePrefix(".") } &&
            host !in allowedPrivateHosts
        ) {
            throw SecurityException("Blocked internal/reserved hostname suffix.")
        }
        if (DECIMAL_OR_HEX_INT_HOST.matches(host) || OCTAL_DOTTED_HOST.matches(host)) {
            throw SecurityException("Blocked non-canonical numeric host encoding.")
        }

        val isIpLiteral = parseIpLiteralOrNull(host)
        if (isIpLiteral != null) {
            if (!isAddressAllowed(isIpLiteral, host, allowLoopback, allowedPrivateHosts)) {
                throw SecurityException("Blocked non-public IP literal target.")
            }
            return
        }

        if ('.' !in host && host != "localhost" && host !in allowedPrivateHosts) {
            throw SecurityException("Blocked single-label internal hostname.")
        }
    }

    /**
     * Returns true only when [rawUrl] is syntactically valid HTTP(S) and its host is a candidate
     * private/LAN destination (not cloud metadata `169.254/16`, unspecified `0.0.0.0`, multicast,
     * zone-scoped IPv6, or obfuscated numeric encoding) that could safely accept an explicit
     * user-approved per-host exception (`SEC-02`).
     */
    fun isPrivateOrLanOverrideEligible(
        rawUrl: String,
        resolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    ): Boolean {
        val trimmed = rawUrl.trim()
        if (!CustomCommandPolicy.isHttpUrl(trimmed)) return false
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme !in setOf("http", "https") || uri.rawUserInfo != null) return false
        val host = uri.host?.trim()?.lowercase(Locale.ROOT)?.removePrefix("[")?.removeSuffix("]") ?: return false
        if (host.isBlank() || '%' in host) return false
        if (DECIMAL_OR_HEX_INT_HOST.matches(host) || OCTAL_DOTTED_HOST.matches(host)) return false

        val literal = parseIpLiteralOrNull(host)
        val addresses = if (literal != null) listOf(literal) else runCatching { resolver(host) }.getOrNull().orEmpty()
        for (addr in addresses) {
            if (addr.isAnyLocalAddress || addr.isMulticastAddress || addr.isLinkLocalAddress) return false
            val bytes = addr.address
            if (bytes.size == 4) {
                val b0 = bytes[0].toInt() and 0xFF
                val b1 = bytes[1].toInt() and 0xFF
                if (b0 == 0 || (b0 == 169 && b1 == 254) || b0 >= 224) return false
            }
        }
        return true
    }

    fun validateAndResolve(
        rawUrl: String,
        resolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
        allowLoopback: Boolean = false,
        allowedPrivateHosts: Set<String> = emptySet(),
    ): ValidatedNetworkTarget {
        val uri = validateUrlSyntax(rawUrl, allowLoopback, allowedPrivateHosts)
        val scheme = uri.scheme.lowercase(Locale.ROOT)
        val host = uri.host.lowercase(Locale.ROOT).removePrefix("[").removeSuffix("]")
        val port = if (uri.port > 0) uri.port else if (scheme == "https") 443 else 80
        val addresses = resolveAndValidateHost(
            host = host,
            resolver = resolver,
            allowLoopback = allowLoopback,
            allowedPrivateHosts = allowedPrivateHosts,
        )
        return ValidatedNetworkTarget(
            url = uri.toString(),
            scheme = scheme,
            host = host,
            port = port,
            pinnedAddresses = addresses,
        )
    }

    fun resolveAndValidateHost(
        host: String,
        resolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
        allowLoopback: Boolean = false,
        allowedPrivateHosts: Set<String> = emptySet(),
    ): List<InetAddress> {
        val normalizedHost = host.trim().lowercase(Locale.ROOT).removePrefix("[").removeSuffix("]")
        validateHostnameOrLiteralSyntax(normalizedHost, allowLoopback, allowedPrivateHosts)
        val literal = parseIpLiteralOrNull(normalizedHost)
        if (literal != null) {
            if (!isAddressAllowed(literal, normalizedHost, allowLoopback, allowedPrivateHosts)) {
                throw SecurityException("Blocked non-public IP literal address.")
            }
            return listOf(literal)
        }

        val resolved = resolver(normalizedHost)
        if (resolved.isEmpty()) {
            throw IOException("DNS resolution returned no addresses.")
        }
        // Reject mixed public/private DNS responses so an attacker cannot sneak a private IP in alongside a public one.
        for (addr in resolved) {
            if (!isAddressAllowed(addr, normalizedHost, allowLoopback, allowedPrivateHosts)) {
                throw SecurityException("Blocked DNS result resolving to non-public address space.")
            }
        }
        return resolved
    }

    fun isAddressAllowed(
        address: InetAddress,
        host: String = address.hostAddress.orEmpty(),
        allowLoopback: Boolean = false,
        allowedPrivateHosts: Set<String> = emptySet(),
    ): Boolean {
        val normalizedHost = host.trim().lowercase(Locale.ROOT).removePrefix("[").removeSuffix("]")
        if (normalizedHost in allowedPrivateHosts) return true
        if (allowLoopback && address.isLoopbackAddress) return true
        return isPublicRoutableAddress(address)
    }

    fun isPublicRoutableAddress(address: InetAddress): Boolean {
        val bytes = address.address
        if (bytes.size == 4) {
            return isPublicIpv4Bytes(bytes)
        }
        if (bytes.size == 16) {
            if (address is Inet6Address && address.scopeId != 0) return false
            // Unwrap IPv4-mapped (::ffff:0:0/96) and IPv4-compatible (::/96) addresses
            val isIpv4Mapped = (0..9).all { bytes[it] == 0.toByte() } &&
                bytes[10] == 0xff.toByte() && bytes[11] == 0xff.toByte()
            val isIpv4Compatible = (0..11).all { bytes[it] == 0.toByte() }
            if (isIpv4Mapped || isIpv4Compatible) {
                val ipv4 = bytes.copyOfRange(12, 16)
                return isPublicIpv4Bytes(ipv4)
            }
            // Reject NAT64 well-known prefix 64:ff9b::/96 and local 64:ff9b:1::/48 if embedding non-public v4
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            val b3 = bytes[3].toInt() and 0xFF
            if (b0 == 0x00 && b1 == 0x64 && b2 == 0xff && b3 == 0x9b) {
                val ipv4 = bytes.copyOfRange(12, 16)
                if (!isPublicIpv4Bytes(ipv4)) return false
            }

            if (address.isAnyLocalAddress || address.isLoopbackAddress ||
                address.isLinkLocalAddress || address.isMulticastAddress ||
                address.isSiteLocalAddress
            ) {
                return false
            }
            // Unique Local Addresses fc00::/7
            if ((b0 and 0xFE) == 0xFC) return false
            // Documentation 2001:db8::/32
            if (b0 == 0x20 && b1 == 0x01 && b2 == 0x0d && b3 == 0xb8) return false
            // Teredo 2001:0000::/32 and Benchmarking 2001:0002::/48
            if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && (b3 == 0x00 || b3 == 0x02)) return false
            // Discard 0100::/64
            if (b0 == 0x01 && b1 == 0x00 && b2 == 0x00 && b3 == 0x00) return false
            return true
        }
        return false
    }

    private fun isPublicIpv4Bytes(bytes: ByteArray): Boolean {
        if (bytes.size != 4) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF

        if (b0 == 0) return false // 0.0.0.0/8 ("this network")
        if (b0 == 10) return false // 10.0.0.0/8 RFC 1918
        if (b0 == 100 && b1 in 64..127) return false // 100.64.0.0/10 CGNAT RFC 6598
        if (b0 == 127) return false // 127.0.0.0/8 loopback
        if (b0 == 169 && b1 == 254) return false // 169.254.0.0/16 link-local & cloud metadata
        if (b0 == 172 && b1 in 16..31) return false // 172.16.0.0/12 RFC 1918
        if (b0 == 192 && b1 == 0 && b2 == 0) return false // 192.0.0.0/24 IETF protocol
        if (b0 == 192 && b1 == 0 && b2 == 2) return false // 192.0.2.0/24 TEST-NET-1
        if (b0 == 192 && b1 == 88 && b2 == 99) return false // 192.88.99.0/24 deprecated 6to4 relay
        if (b0 == 192 && b1 == 168) return false // 192.168.0.0/16 RFC 1918
        if (b0 == 198 && (b1 == 18 || b1 == 19)) return false // 198.18.0.0/15 benchmarking
        if (b0 == 198 && b1 == 51 && b2 == 100) return false // 198.51.100.0/24 TEST-NET-2
        if (b0 == 203 && b1 == 0 && b2 == 113) return false // 203.0.113.0/24 TEST-NET-3
        if (b0 >= 224) return false // 224.0.0.0/4 multicast + 240.0.0.0/4 reserved + 255.255.255.255 broadcast
        return true
    }

    internal fun parseIpLiteralOrNull(host: String): InetAddress? {
        val clean = host.trim().removePrefix("[").removeSuffix("]")
        if (clean.isEmpty()) return null
        val dottedQuad = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""").matchEntire(clean)
        if (dottedQuad != null) {
            val octets = dottedQuad.groupValues.drop(1).map { part ->
                if (part.length > 1 && part.startsWith('0')) return null
                part.toIntOrNull()?.takeIf { it in 0..255 } ?: return null
            }
            return InetAddress.getByAddress(ByteArray(4) { idx -> octets[idx].toByte() })
        }
        if (':' in clean) {
            return runCatching {
                val parsed = InetAddress.getByName("[$clean]")
                if (parsed is Inet6Address || parsed is Inet4Address) parsed else null
            }.getOrNull()
        }
        return null
    }

    /**
     * OkHttp [Dns] implementation that validates every resolved address and pins the approved result
     * per hostname for the lifetime of the client/request to prevent DNS rebinding attacks.
     */
    internal class PinningDns(
        private val resolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
        private val allowLoopback: Boolean = false,
        private val allowedPrivateHosts: Set<String> = emptySet(),
    ) : Dns {
        private val pinned = ConcurrentHashMap<String, List<InetAddress>>()

        override fun lookup(hostname: String): List<InetAddress> {
            val key = hostname.trim().lowercase(Locale.ROOT)
            pinned[key]?.let { return it }
            val validated = resolveAndValidateHost(
                host = key,
                resolver = resolver,
                allowLoopback = allowLoopback,
                allowedPrivateHosts = allowedPrivateHosts,
            )
            val existing = pinned.putIfAbsent(key, validated)
            return existing ?: validated
        }
    }
}

/**
 * Per-job authenticated loopback proxy for `yt-dlp --proxy` (`SEC-02`, `SEC-14`).
 *
 * - Bound strictly to `127.0.0.1` and protected by a per-instance random proxy credential so other
 *   local processes cannot use it as an open proxy.
 * - For HTTPS `CONNECT` tunnels: validates target host & resolves DNS once via [NetworkTargetPolicy],
 *   rejects private/loopback/CGNAT/link-local addresses, and opens the raw TCP tunnel directly to the
 *   pinned validated [InetAddress] (no TLS interception or CA injection).
 * - For plain `http://` requests: enforces the same egress/pinning check and strips sensitive headers
 *   (`Cookie`, `Authorization`, `Proxy-Authorization`, API keys) per `SEC-14`.
 */
internal class LoopbackEgressProxy(
    private val resolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    private val allowLoopbackForTest: Boolean = false,
    private val allowedPrivateHosts: Set<String> = emptySet(),
) : Closeable {
    private val closed = AtomicBoolean(false)
    private val random = SecureRandom()
    private val username = "vrka" + Long.toHexStringOrZero(random.nextLong())
    private val password = Long.toHexStringOrZero(random.nextLong()) + Long.toHexStringOrZero(random.nextLong())
    private val expectedAuthHeader = "Basic " + Base64.getEncoder()
        .encodeToString("$username:$password".toByteArray(Charsets.UTF_8))

    private val serverSocket: ServerSocket = ServerSocket(
        0,
        32,
        InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)),
    )
    private val executor: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "vrka-egress-proxy").apply { isDaemon = true }
    }

    val port: Int = serverSocket.localPort
    val proxyUrl: String = "http://$username:$password@127.0.0.1:$port"

    private val acceptThread: Thread = Thread({
        while (!closed.get() && !serverSocket.isClosed) {
            val client = try {
                serverSocket.accept()
            } catch (_: IOException) {
                break
            }
            executor.submit { handleClient(client) }
        }
    }, "vrka-egress-accept").apply {
        isDaemon = true
        start()
    }

    private fun handleClient(client: Socket) {
        client.use { sock ->
            sock.soTimeout = 30_000
            val input = BufferedInputStream(sock.getInputStream())
            val output = sock.getOutputStream()

            val requestHead = readHttpHeaderBlock(input) ?: return
            val lines = requestHead.split("\r\n")
            val requestLine = lines.firstOrNull().orEmpty()
            val parts = requestLine.split(' ')
            if (parts.size < 3) {
                writeSimpleResponse(output, 400, "Bad Request")
                return
            }
            val method = parts[0].uppercase(Locale.ROOT)
            val target = parts[1]
            val httpVersion = parts[2]
            val headers = lines.drop(1).filter { it.contains(':') }

            val providedProxyAuth = headers
                .firstOrNull { it.substringBefore(':').trim().equals("Proxy-Authorization", ignoreCase = true) }
                ?.substringAfter(':')
                ?.trim()
            if (providedProxyAuth != expectedAuthHeader) {
                writeSimpleResponse(output, 407, "Proxy Authentication Required", "Proxy-Authenticate: Basic realm=\"VRKA\"\r\n")
                return
            }

            if (method == "CONNECT") {
                handleConnect(target, httpVersion, input, output)
            } else {
                handlePlainHttp(method, target, httpVersion, headers, input, output)
            }
        }
    }

    private fun handleConnect(
        authority: String,
        httpVersion: String,
        clientIn: InputStream,
        clientOut: OutputStream,
    ) {
        val (host, port) = parseAuthority(authority, defaultPort = 443) ?: run {
            writeSimpleResponse(clientOut, 400, "Bad Request")
            return
        }
        val validated = try {
            NetworkTargetPolicy.validateAndResolve(
                rawUrl = "https://$host:$port/",
                resolver = resolver,
                allowLoopback = allowLoopbackForTest,
                allowedPrivateHosts = allowedPrivateHosts,
            )
        } catch (se: SecurityException) {
            writeSimpleResponse(clientOut, 403, "Forbidden by VRKA Egress Policy")
            return
        } catch (_: Exception) {
            writeSimpleResponse(clientOut, 502, "Bad Gateway")
            return
        }

        val upstream = connectFirstValidatedAddress(validated.pinnedAddresses, validated.port) ?: run {
            writeSimpleResponse(clientOut, 502, "Bad Gateway")
            return
        }
        upstream.use { remote ->
            remote.soTimeout = 60_000
            clientOut.write("$httpVersion 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII))
            clientOut.flush()

            val t1 = executor.submit { relayBytes(clientIn, remote.getOutputStream()) }
            val t2 = executor.submit { relayBytes(remote.getInputStream(), clientOut) }
            runCatching { t1.get() }
            runCatching { t2.get() }
        }
    }

    private fun handlePlainHttp(
        method: String,
        rawUrl: String,
        httpVersion: String,
        headers: List<String>,
        clientIn: InputStream,
        clientOut: OutputStream,
    ) {
        val validated = try {
            NetworkTargetPolicy.validateAndResolve(
                rawUrl = rawUrl,
                resolver = resolver,
                allowLoopback = allowLoopbackForTest,
                allowedPrivateHosts = allowedPrivateHosts,
            )
        } catch (_: SecurityException) {
            writeSimpleResponse(clientOut, 403, "Forbidden by VRKA Egress Policy")
            return
        } catch (_: Exception) {
            writeSimpleResponse(clientOut, 502, "Bad Gateway")
            return
        }

        if (validated.scheme != "http") {
            writeSimpleResponse(clientOut, 400, "Only HTTP proxy URLs or CONNECT supported")
            return
        }

        val uri = URI(validated.url)
        val pathAndQuery = buildString {
            append(uri.rawPath?.ifEmpty { "/" } ?: "/")
            if (!uri.rawQuery.isNullOrEmpty()) append('?').append(uri.rawQuery)
        }

        val upstream = connectFirstValidatedAddress(validated.pinnedAddresses, validated.port) ?: run {
            writeSimpleResponse(clientOut, 502, "Bad Gateway")
            return
        }
        upstream.use { remote ->
            remote.soTimeout = 60_000
            val out = remote.getOutputStream()
            val reqBuf = StringBuilder()
            reqBuf.append("$method $pathAndQuery $httpVersion\r\n")
            var hasConnection = false
            var contentLength = 0L
            for (hdr in headers) {
                val name = hdr.substringBefore(':').trim()
                val value = hdr.substringAfter(':', "").trim()
                val lower = name.lowercase(Locale.ROOT)
                // Strip proxy headers, ALL credentials, and HTTPS Referer/Origin on cleartext HTTP (SEC-14).
                if (lower == "proxy-authorization" ||
                    lower == "proxy-connection" ||
                    HeaderValidation.isSensitiveHeader(name) ||
                    ((lower == "referer" || lower == "origin") && value.startsWith("https://", ignoreCase = true))
                ) {
                    continue
                }
                if (lower == "connection") hasConnection = true
                if (lower == "content-length") {
                    contentLength = value.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                }
                reqBuf.append(hdr).append("\r\n")
            }
            if (!hasConnection) reqBuf.append("Connection: close\r\n")
            reqBuf.append("\r\n")
            out.write(reqBuf.toString().toByteArray(Charsets.ISO_8859_1))
            out.flush()

            val t1 = if (contentLength > 0L) {
                executor.submit { relayFixedBytes(clientIn, out, contentLength) }
            } else {
                null
            }
            relayBytes(remote.getInputStream(), clientOut)
            runCatching { t1?.get() }
        }
    }

    private fun relayFixedBytes(src: InputStream, dst: OutputStream, byteCount: Long) {
        val buf = ByteArray(16 * 1024)
        var remaining = byteCount
        try {
            while (remaining > 0L) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val n = src.read(buf, 0, toRead)
                if (n < 0) break
                dst.write(buf, 0, n)
                dst.flush()
                remaining -= n
            }
        } catch (_: IOException) {
        }
    }

    private fun connectFirstValidatedAddress(addresses: List<InetAddress>, port: Int): Socket? {
        for (addr in addresses) {
            val s = Socket()
            try {
                s.connect(InetSocketAddress(addr, port), 10_000)
                return s
            } catch (_: IOException) {
                runCatching { s.close() }
            }
        }
        return null
    }

    private fun relayBytes(src: InputStream, dst: OutputStream) {
        val buf = ByteArray(16 * 1024)
        try {
            while (true) {
                val n = src.read(buf)
                if (n < 0) break
                dst.write(buf, 0, n)
                dst.flush()
            }
        } catch (_: IOException) {
        }
    }

    private fun readHttpHeaderBlock(input: InputStream): String? {
        val buf = ByteArray(16 * 1024)
        var len = 0
        while (len < buf.size) {
            val b = try {
                input.read()
            } catch (_: IOException) {
                return null
            }
            if (b < 0) throw EOFException()
            buf[len++] = b.toByte()
            if (len >= 4 &&
                buf[len - 4] == '\r'.code.toByte() &&
                buf[len - 3] == '\n'.code.toByte() &&
                buf[len - 2] == '\r'.code.toByte() &&
                buf[len - 1] == '\n'.code.toByte()
            ) {
                return String(buf, 0, len - 4, Charsets.ISO_8859_1)
            }
        }
        return null
    }

    private fun writeSimpleResponse(output: OutputStream, code: Int, message: String, extraHeaders: String = "") {
        val resp = "HTTP/1.1 $code $message\r\n${extraHeaders}Content-Length: 0\r\nConnection: close\r\n\r\n"
        runCatching {
            output.write(resp.toByteArray(Charsets.US_ASCII))
            output.flush()
        }
    }

    private fun parseAuthority(authority: String, defaultPort: Int): Pair<String, Int>? {
        val trimmed = authority.trim()
        if (trimmed.isEmpty()) return null
        return if (trimmed.startsWith('[')) {
            val endBracket = trimmed.indexOf(']')
            if (endBracket <= 1) return null
            val host = trimmed.substring(1, endBracket)
            val port = if (endBracket + 1 < trimmed.length && trimmed[endBracket + 1] == ':') {
                trimmed.substring(endBracket + 2).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            } else {
                defaultPort
            }
            host to port
        } else {
            val colon = trimmed.indexOf(':')
            if (colon < 0) trimmed to defaultPort
            else {
                val host = trimmed.substring(0, colon)
                val port = trimmed.substring(colon + 1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                host to port
            }
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { serverSocket.close() }
            runCatching { executor.shutdownNow() }
        }
    }

    private companion object {
        fun Long.Companion.toHexStringOrZero(value: Long): String =
            java.lang.Long.toHexString(value).padStart(16, '0')
    }
}
