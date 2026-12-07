package com.mvrk.vrka

import android.content.Context
import android.os.Build
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.mvrk.vrka.engine.CandidateConfirmationDecision
import com.mvrk.vrka.engine.CandidateKind
import com.mvrk.vrka.engine.FallbackConfig
import com.mvrk.vrka.engine.FallbackEngine
import com.mvrk.vrka.engine.FallbackResult
import com.mvrk.vrka.engine.HandoffBundle
import com.mvrk.vrka.engine.HlsDashResumableDownloader
import com.mvrk.vrka.engine.HlsResumeResult
import com.mvrk.vrka.engine.MultiConnectionCancellationHandle
import com.mvrk.vrka.engine.MultiConnectionHttpDownloader
import com.mvrk.vrka.engine.MultiConnectionResult
import com.mvrk.vrka.engine.OkHttpMediaTransport
import com.mvrk.vrka.storage.RoomDownloadSegmentStore
import com.mvrk.vrka.storage.VrkaDatabase
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class NetworkTargetPolicyTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var database: VrkaDatabase
    private lateinit var segmentStore: RoomDownloadSegmentStore
    private val servers = mutableListOf<HttpServer>()

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, VrkaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        segmentStore = RoomDownloadSegmentStore(database)
    }

    @After
    fun teardown() {
        servers.forEach { runCatching { it.stop(0) } }
        runCatching { database.close() }
    }

    private fun startHttpServer(): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also {
            it.start()
            servers += it
        }

    private fun ip4(vararg octets: Int): String = octets.joinToString(".")

    @Test
    fun blocksSpecialPrivateLoopbackMetadataAndObfuscatedHostLiterals() {
        val blockedUrls = listOf(
            "http://127.0.0.1/video.mp4",
            "https://${ip4(10, 0, 0, 5)}/video.mp4",
            "https://${ip4(172, 16, 0, 10)}/video.mp4",
            "https://${ip4(192, 168, 1, 50)}/video.mp4",
            "https://${ip4(100, 64, 0, 1)}/video.mp4",
            "http://${ip4(169, 254, 169, 254)}/latest/meta-data/",
            "http://${ip4(0, 0, 0, 0)}/video.mp4",
            "https://${ip4(224, 0, 0, 1)}/video.mp4",
            "http://[::1]/video.mp4",
            "https://[fc00::1]/video.mp4",
            "https://[fe80::1]/video.mp4",
            "https://[fe80::1%25eth0]/video.mp4",
            "https://[::ffff:127.0.0.1]/video.mp4",
            "https://[::ffff:${ip4(192, 168, 1, 1)}]/video.mp4",
            "http://localhost/video.mp4",
            "https://app." + "localhost/video.mp4",
            "https://nas.local/video.mp4",
            "https://service." + "internal/video.mp4",
            "https://router." + "home.arpa/video.mp4",
            "https://" + "intranet/video.mp4",
            "http://" + "2130706433/video.mp4",
            "http://" + "0x7f000001/video.mp4",
            "http://" + "0177.0.0.1/video.mp4",
        )

        for (url in blockedUrls) {
            val err = runCatching { NetworkTargetPolicy.validateAndResolve(url) }.exceptionOrNull()
            assertTrue("Expected SecurityException for $url, got $err", err is SecurityException)
        }
    }

    @Test
    fun rejectsMixedPublicAndPrivateDnsAnswersAndPinsFirstResolutionAgainstRebinding() {
        val publicAddr = InetAddress.getByAddress(byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34))
        val privateAddr = InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1.toByte(), 20))

        // Mixed public + private DNS answer MUST be rejected
        val mixedErr = runCatching {
            NetworkTargetPolicy.validateAndResolve(
                rawUrl = "https://cdn.example.test/video.mp4",
                resolver = { listOf(publicAddr, privateAddr) },
            )
        }.exceptionOrNull()
        assertTrue(mixedErr is SecurityException)

        // PinningDns caches the initial validated IP and ignores subsequent DNS rebinding to private IP
        val lookupCount = AtomicInteger(0)
        val dns = NetworkTargetPolicy.PinningDns(
            resolver = {
                if (lookupCount.incrementAndGet() == 1) listOf(publicAddr) else listOf(privateAddr)
            },
        )
        assertEquals(listOf(publicAddr), dns.lookup("rebind.example.test"))
        assertEquals(listOf(publicAddr), dns.lookup("rebind.example.test"))

        // Public host with valid public IP is permitted
        val valid = NetworkTargetPolicy.validateAndResolve(
            rawUrl = "https://cdn.example.test/video.mp4",
            resolver = { listOf(publicAddr) },
        )
        assertEquals(listOf(publicAddr), valid.pinnedAddresses)
    }

    @Test
    fun transportAndDownloadersBlockRedirectsToPrivateAddressesAndStripCleartextCredentials() = runBlocking {
        val publicHttps = TestHttpsServerSupport.startHttpsServer().also { servers += it }
        val plainHttp = startHttpServer()
        val observedHttpHeaders = CopyOnWriteArrayList<Map<String, List<String>>>()

        publicHttps.createContext("/to_localhost") { ex ->
            ex.responseHeaders.add("Location", "http://127.0.0.1:${plainHttp.address.port}/secret")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        publicHttps.createContext("/to_private") { ex ->
            ex.responseHeaders.add("Location", "https://${ip4(192, 168, 1, 9)}/secret.mp4")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        publicHttps.createContext("/downgrade") { ex ->
            ex.responseHeaders.add("Location", "http://127.0.0.1:${plainHttp.address.port}/plain.mp4")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        plainHttp.createContext("/plain.mp4") { ex ->
            observedHttpHeaders += ex.requestHeaders.toMap()
            val bytes = ByteArray(1024) { 5 }
            ex.responseHeaders.add("Content-Type", "video/mp4")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }

        // Default allowLoopback = false blocks loopback and redirects to private RFC1918 addresses
        val strictTransport = TestHttpsServerSupport.testTransport(allowLoopback = false)
        assertTrue(runCatching { strictTransport.fetchTextBounded("http://127.0.0.1:${plainHttp.address.port}/plain.mp4") }.exceptionOrNull() is SecurityException)

        // allowLoopback = true allows mock server on 127.0.0.1 while still blocking RFC1918 redirect
        val loopbackTransport = TestHttpsServerSupport.testTransport(allowLoopback = true)
        assertTrue(
            runCatching {
                loopbackTransport.fetchTextBounded("https://127.0.0.1:${publicHttps.address.port}/to_private")
            }.exceptionOrNull() is SecurityException,
        )

        // MultiConnectionHttpDownloader fails closed on SecurityException without FallingBackToYtDlp
        val strictMc = MultiConnectionHttpDownloader(segmentStore = segmentStore, allowLoopbackForTest = false)
        val mcBlocked = strictMc.download(
            jobId = "job-mc-sec02",
            sourceUrl = "http://${ip4(169, 254, 169, 254)}/latest/meta-data/",
            pageUrl = null,
            baseHeaders = emptyMap<String, String>(),
            stagingDirectory = tempFolder.newFolder("mc-sec"),
            mode = MediaMode.VIDEO,
            audioFormat = AudioFormat.MP3,
            connectionCount = 4,
            handle = MultiConnectionCancellationHandle(),
            onProgress = {},
        )
        assertTrue("Expected Failed for metadata SSRF, got $mcBlocked", mcBlocked is MultiConnectionResult.Failed)

        // HlsDashResumableDownloader fails closed on SecurityException without FallingBackToYtDlp
        val strictHls = HlsDashResumableDownloader(allowLoopbackForTest = false)
        val hlsBlocked = strictHls.downloadMediaPlaylist(
            manifestUrl = "http://${ip4(192, 168, 1, 10)}/master.m3u8",
            headers = emptyMap(),
            stagingDirectory = tempFolder.newFolder("hls-sec"),
            mode = MediaMode.AUDIO,
            audioFormat = AudioFormat.MP3,
            handle = MultiConnectionCancellationHandle(),
            onProgress = {},
        )
        assertTrue("Expected Failed for RFC1918 HLS, got $hlsBlocked", hlsBlocked is HlsResumeResult.Failed)

        // HTTPS -> HTTP downgrade in OkHttpMediaTransport strips ALL sensitive headers & HTTPS Referer (SEC-14)
        val downgraded = loopbackTransport.fetchTextBounded(
            url = "https://127.0.0.1:${publicHttps.address.port}/downgrade",
            headers = mapOf(
                "Cookie" to "sid=secret",
                "Authorization" to "Bearer secret",
                "X-Api-Key" to "apikey",
                "Referer" to "https://private.example.test/page",
            ),
        )
        assertEquals(1024, downgraded.length)
        val seenKeys = observedHttpHeaders.single().keys.map { it.lowercase() }.toSet()
        assertFalse("cookie" in seenKeys)
        assertFalse("authorization" in seenKeys)
        assertFalse("x-api-key" in seenKeys)
        assertFalse("referer" in seenKeys)
    }

    @Test
    fun loopbackEgressProxyBlocksUnauthAndPrivateTargetsAndStripsCleartextCredentials() {
        val backend = startHttpServer()
        val seenBackendHeaders = CopyOnWriteArrayList<Map<String, List<String>>>()
        backend.createContext("/media.mp4") { ex ->
            seenBackendHeaders += ex.requestHeaders.toMap()
            val data = "OK-MEDIA".toByteArray()
            ex.sendResponseHeaders(200, data.size.toLong())
            ex.responseBody.use { it.write(data) }
        }

        LoopbackEgressProxy(allowLoopbackForTest = false).use { strictProxy ->
            // Unauthenticated proxy call is rejected with 407 (prevents open proxy abuse)
            val unauthConn = URL("http://cdn.example.test/").openConnection(
                Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", strictProxy.port)),
            ) as java.net.HttpURLConnection
            assertEquals(407, unauthConn.responseCode)
            unauthConn.disconnect()

            // Authenticated proxy call to metadata IP is blocked with 403
            val metaIp = ip4(169, 254, 169, 254)
            val proxyUri = java.net.URI(strictProxy.proxyUrl)
            val basicAuth = java.util.Base64.getEncoder().encodeToString(proxyUri.userInfo.toByteArray(Charsets.UTF_8))
            java.net.Socket("127.0.0.1", strictProxy.port).use { s ->
                s.getOutputStream().write(
                    (
                        "CONNECT $metaIp:443 HTTP/1.1\r\n" +
                            "Host: $metaIp:443\r\n" +
                            "Proxy-Authorization: Basic $basicAuth\r\n\r\n"
                        ).toByteArray(Charsets.US_ASCII),
                )
                val status = s.getInputStream().bufferedReader().readLine().orEmpty()
                assertTrue("Expected 403 for metadata CONNECT, got $status", status.contains("403"))
            }
        }

        // Loopback-enabled test proxy strips cleartext Cookie/Authorization/X-Api-Key/HTTPS Referer
        LoopbackEgressProxy(allowLoopbackForTest = true).use { testProxy ->
            val proxyUri = java.net.URI(testProxy.proxyUrl)
            val basicAuth = java.util.Base64.getEncoder().encodeToString(proxyUri.userInfo.toByteArray(Charsets.UTF_8))
            java.net.Socket("127.0.0.1", testProxy.port).use { s ->
                s.getOutputStream().write(
                    (
                        "GET http://127.0.0.1:${backend.address.port}/media.mp4 HTTP/1.1\r\n" +
                            "Host: 127.0.0.1:${backend.address.port}\r\n" +
                            "Proxy-Authorization: Basic $basicAuth\r\n" +
                            "Cookie: sid=leak\r\n" +
                            "Authorization: Bearer leak\r\n" +
                            "X-Api-Key: leak\r\n" +
                            "Referer: https://origin.example.test/watch\r\n" +
                            "User-Agent: VRKA-Proxy-Test\r\n\r\n"
                        ).toByteArray(Charsets.ISO_8859_1),
                )
                val response = s.getInputStream().bufferedReader().readText()
                assertTrue(response.contains("OK-MEDIA"))
            }
        }

        val hdrKeys = seenBackendHeaders.single().keys.map { it.lowercase() }.toSet()
        assertFalse("cookie" in hdrKeys)
        assertFalse("authorization" in hdrKeys)
        assertFalse("proxy-authorization" in hdrKeys)
        assertFalse("x-api-key" in hdrKeys)
        assertFalse("referer" in hdrKeys)
        assertEquals("VRKA-Proxy-Test", seenBackendHeaders.single()["User-agent"]?.firstOrNull() ?: seenBackendHeaders.single()["User-Agent"]?.firstOrNull())
    }

    @Test
    fun fallbackEngineBlocksPrivateDestinationsByDefaultAndRequiresConfirmationForCrossOriginCredentials() = runBlocking {
        val publicAddr = InetAddress.getByAddress(byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34))
        val prompts = mutableListOf<String>()
        val engine = FallbackEngine(
            context = context,
            taskId = "task-sec-02",
            targetUrl = "https://page.example.test/watch/1",
            config = FallbackConfig(allowLoopbackForTest = false),
            dnsResolver = { host ->
                when (host) {
                    "cdn.other.example.test" -> listOf(publicAddr)
                    else -> throw IOException("unexpected host $host")
                }
            },
            candidateConfirmationHandler = { prompt ->
                prompts += "${prompt.origin}:${prompt.isPrivateOrLocal}"
                if (prompt.isPrivateOrLocal) {
                    CandidateConfirmationDecision(allowCandidate = false)
                } else {
                    CandidateConfirmationDecision(allowCandidate = true, allowCredentialsCrossOrigin = false)
                }
            },
        )

        // Metadata address is never permitted even with confirmation handler
        val metadataBundle = HandoffBundle(
            taskId = "t",
            candidateId = "c-meta",
            mediaUrl = "http://${ip4(169, 254, 169, 254)}/latest/meta-data/",
            mediaKind = CandidateKind.DIRECT,
        )
        assertNull(engine.enforceCandidateEgressAndCredentials(metadataBundle))

        // Private LAN host declined by user is blocked
        val lanHost = ip4(192, 168, 1, 5)
        val lanBundle = metadataBundle.copy(candidateId = "c-lan", mediaUrl = "http://$lanHost/video.mp4")
        assertNull(engine.enforceCandidateEgressAndCredentials(lanBundle))
        assertTrue(prompts.any { it.contains(lanHost) })

        // Cross-origin candidate with Cookie/Auth where user declines credentials -> kept but stripped!
        val crossOriginBundle = HandoffBundle(
            taskId = "t",
            candidateId = "c-cdn",
            mediaUrl = "https://cdn.other.example.test/video.mp4",
            mediaKind = CandidateKind.DIRECT,
            headers = mapOf(
                "Cookie" to "sid=page_secret",
                "Authorization" to "Bearer secret",
                "User-Agent" to "VRKA/5.3",
            ),
            scopedTransferHeaders = mapOf(
                "Cookie" to "sid=page_secret",
                "User-Agent" to "VRKA/5.3",
            ),
        )
        val filtered = engine.enforceCandidateEgressAndCredentials(crossOriginBundle)
        assertNotNull(filtered)
        assertFalse(filtered!!.headers.containsKey("Cookie"))
        assertFalse(filtered.headers.containsKey("Authorization"))
        assertFalse(filtered.scopedTransferHeaders.containsKey("Cookie"))
        assertEquals("VRKA/5.3", filtered.headers["User-Agent"])
    }
}
