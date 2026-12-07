package com.mvrk.vrka

import com.mvrk.vrka.engine.HlsDashResumableDownloader
import com.mvrk.vrka.engine.MediaHttpTransport
import com.mvrk.vrka.engine.MultiConnectionHttpDownloader
import com.mvrk.vrka.engine.OkHttpMediaTransport
import com.mvrk.vrka.storage.DownloadSegmentStore
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import okhttp3.OkHttpClient
import java.io.File
import java.net.InetSocketAddress
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * JVM test helper spinning up local TLS 1.2+ [HttpsServer] instances bound to `127.0.0.1`
 * with an ephemeral self-signed keystore generated via JDK `keytool`.
 *
 * Production code NEVER embeds or trusts self-signed certificates; only unit tests inject
 * [testOkHttpClient] to test HTTPS same-origin vs cross-origin and HTTPS->HTTP downgrade behavior.
 */
internal object TestHttpsServerSupport {
    private val material: TlsMaterial by lazy { createTlsMaterial() }

    data class TlsMaterial(
        val sslContext: SSLContext,
        val trustManager: X509TrustManager,
    )

    fun startHttpsServer(): HttpsServer {
        val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.httpsConfigurator = HttpsConfigurator(material.sslContext)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()
        server.start()
        return server
    }

    fun testOkHttpClient(allowLoopback: Boolean = true): OkHttpClient =
        MultiConnectionHttpDownloader.defaultClient(allowLoopbackForTest = allowLoopback)
            .newBuilder()
            .sslSocketFactory(material.sslContext.socketFactory, material.trustManager)
            .hostnameVerifier { hostname, _ ->
                hostname == "127.0.0.1" || hostname == "localhost" || hostname.endsWith(".example.test")
            }
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()

    fun testTransport(allowLoopback: Boolean = true): MediaHttpTransport =
        OkHttpMediaTransport(
            client = testOkHttpClient(allowLoopback = allowLoopback),
            allowLoopbackForTest = allowLoopback,
        )

    fun testHlsDownloader(
        allowLoopback: Boolean = true,
        sleeper: suspend (Long) -> Unit = { ms -> kotlinx.coroutines.delay(ms) },
    ): HlsDashResumableDownloader = HlsDashResumableDownloader(
        client = testOkHttpClient(allowLoopback = allowLoopback),
        allowLoopbackForTest = allowLoopback,
        sleeper = sleeper,
    )

    fun testMultiDownloader(
        segmentStore: DownloadSegmentStore,
        minBytesPerConnection: Long = 1024L,
        allowLoopback: Boolean = true,
        sleeper: suspend (Long) -> Unit = { ms -> kotlinx.coroutines.delay(ms) },
    ): MultiConnectionHttpDownloader = MultiConnectionHttpDownloader(
        segmentStore = segmentStore,
        client = testOkHttpClient(allowLoopback = allowLoopback),
        minBytesPerConnection = minBytesPerConnection,
        allowLoopbackForTest = allowLoopback,
        sleeper = sleeper,
    )

    private fun createTlsMaterial(): TlsMaterial {
        val javaHome = File(System.getProperty("java.home"))
        val keytoolName = if (System.getProperty("os.name").lowercase().contains("win")) "keytool.exe" else "keytool"
        val keytool = File(File(javaHome, "bin"), keytoolName).takeIf { it.isFile }?.absolutePath ?: keytoolName
        val keystoreFile = File.createTempFile("vrka_test_tls_", ".p12").apply {
            delete()
            deleteOnExit()
        }
        val pass = "vrkatestpass"
        val proc = ProcessBuilder(
            keytool,
            "-genkeypair",
            "-alias", "vrka-test",
            "-keyalg", "RSA",
            "-keysize", "2048",
            "-validity", "7",
            "-dname", "CN=localhost,O=VRKA-Test",
            "-ext", "SAN=ip:127.0.0.1,dns:localhost,dns:origin-a.example.test,dns:origin-b.example.test",
            "-storetype", "PKCS12",
            "-keystore", keystoreFile.absolutePath,
            "-storepass", pass,
            "-keypass", pass,
        ).redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().readText()
        val code = proc.waitFor()
        require(code == 0 && keystoreFile.isFile) { "keytool failed ($code): $out" }

        val ks = KeyStore.getInstance("PKCS12")
        keystoreFile.inputStream().use { ks.load(it, pass.toCharArray()) }

        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, pass.toCharArray())

        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(ks)

        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(kmf.keyManagers, tmf.trustManagers, null)
        val x509Tm = tmf.trustManagers.first { it is X509TrustManager } as X509TrustManager
        return TlsMaterial(sslContext, x509Tm)
    }
}
