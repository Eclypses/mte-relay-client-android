package com.eclypses.relay

import android.os.Build
import android.security.keystore.KeyProperties
import android.security.keystore.KeyProtection
import android.util.Base64
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.eclypses.relay.session.MteProfileSource
import com.eclypses.relay.session.OkHttpRelayControlPlaneClient
import com.eclypses.relay.streaming.RelayStreamingExecutor
import com.eclypses.relay.tls.HandshakeRecord
import com.eclypses.relay.transport.OkHttpRelayTransport
import com.eclypses.relay.transport.RelayHttp
import com.eclypses.relay.transport.RelayStreamingTransportRequest
import com.eclypses.relay.transport.RelayTlsFailure
import java.io.File
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Call
import okhttp3.ConnectionSpec
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.TlsVersion
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedTrustManager
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The client certificate rows on an emulator against the lab (`.reports/tls-native-lab`, its README). Skipped
 * unless the test APK carries the lab PKI:
 *
 * ```
 * gradlew :relay:connectedDebugAndroidTest -PmteArm64Only -PmtlsLabTls=<lab>/tls \
 *   -Pandroid.testInstrumentationRunnerArguments.class=com.eclypses.relay.MtlsLabTest
 * ```
 *
 * R4 with R6, and R5, need the host driver: `adb logcat -v raw -s MtlsLab:I | bash rows.sh` started first, and
 * `-Pandroid.testInstrumentationRunnerArguments.mtlsLabRows=r4r6` (or `r5`). R4b needs `bash short.sh short 3`
 * just before the build and `mtlsLabShort=short`. Rows that pair need the MTE library, so they skip where it
 * does not load.
 */
@RunWith(AndroidJUnit4::class)
class MtlsLabTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val assets = instrumentation.context.assets
    private val arguments = InstrumentationRegistry.getArguments()
    private val mrsA = "https://10.0.2.2:8443"
    private val mrsB = "https://relay.mte.test:8444"
    private val password = "mte-lab".toCharArray()

    @Before
    fun needsLab() {
        assumeTrue("no lab PKI in the test APK; build with -PmtlsLabTls", assets.list("mtls-lab")?.contains("ca.crt") == true)
    }

    private fun file(name: String): ByteArray = assets.open("mtls-lab/$name").use { it.readBytes() }

    private val labCa: X509Certificate by lazy {
        CertificateFactory.getInstance("X.509").generateCertificate(file("ca.crt").inputStream()) as X509Certificate
    }

    private fun identity(name: String) = RelayClientIdentity.pkcs12(file("$name-3des.p12"), password)

    private fun app(listener: EventListener? = null, version: TlsVersion? = null): OkHttpClient {
        val builder = OkHttpClient.Builder().dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                if (hostname.endsWith(".mte.test")) listOf(InetAddress.getByName("10.0.2.2")) else Dns.SYSTEM.lookup(hostname)
        })
        if (listener != null) builder.eventListener(listener)
        if (version != null) {
            builder.connectionSpecs(listOf(ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS).tlsVersions(version).build()))
        }
        return builder.build()
    }

    private fun components(
        identity: RelayClientIdentity?,
        anchors: List<X509Certificate>? = listOf(labCa),
        client: OkHttpClient = app(),
    ) = RelayComponents.create(client, true, true, RelayTlsOptions.Builder().clientIdentity(identity).trustedCertificates(anchors).build())

    private fun step(name: String) = Log.i(TAG, "MTLS_LAB_STEP $name")

    private fun note(message: String) = Log.i(TAG, message)

    // An x86_64 image without ARM translation would run the x86_64 MTE build, which dies with SIGILL on the emulator.
    private fun needsMte() {
        assumeTrue("no arm64-v8a on this image, so no MTE", Build.SUPPORTED_ABIS.contains("arm64-v8a"))
        assumeTrue("the MTE library does not load on this image", !MteProfileSource.profile.probeFailed)
    }

    private fun get(executor: RelayStreamingExecutor, origin: String, route: String = "/echo") =
        executor.executeBuffered("$origin$route", route, null, "GET", ByteArray(0), emptyMap(), null)

    private fun authenticate(c: RelayComponents, origin: String) =
        (c.sessionLifecycleManager.controlPlaneClient as OkHttpRelayControlPlaneClient).authenticate(origin, null)

    private fun lastRecord(c: RelayComponents, host: String, port: Int): HandshakeRecord =
        requireNotNull(c.tls!!.clients().generation.factory.lastRecord(host, port, 0)) { "no handshake record for $host:$port" }

    private inline fun <reified T : Throwable> failure(block: () -> Unit): T {
        try {
            block()
        } catch (thrown: Throwable) {
            if (thrown is T) return thrown
            throw AssertionError("expected ${T::class.java.simpleName}, got $thrown", thrown)
        }
        throw AssertionError("expected ${T::class.java.simpleName}, got no failure")
    }

    // ---- A1 and A3: the whole surface with an identity ----

    private fun everyPath(executor: RelayStreamingExecutor, label: String) {
        val got = get(executor, mrsA)
        assertEquals(200, got.statusCode)
        val body = """{"row":"$label","sdk":${Build.VERSION.SDK_INT}}"""
        val posted = executor.executeBuffered("$mrsA/echo", "/echo", null, "POST", body.toByteArray(), mapOf("Content-Type" to "application/json"), null)
        assertEquals(200, posted.statusCode)
        assertEquals(body, String(posted.payload))

        val events = StringBuilder()
        val done = CountDownLatch(1)
        val error = AtomicReference<String>()
        executor.streamServerSentEvents(
            executor.beginOperation(), "$mrsA/sse/counter?events=3&intervalMs=100", "/sse/counter?events=3&intervalMs=100",
            null, emptyMap(), null,
            object : RelaySseListener {
                override fun onOpened(streamId: String, statusCode: Int, responseHeaders: Map<String, List<String>>) {}
                override fun onData(streamId: String, data: ByteArray) { events.append(String(data)) }
                override fun onCompleted(streamId: String) = done.countDown()
                override fun onCancelled(streamId: String) = done.countDown()
                override fun onError(streamId: String, statusCode: Int, errorMessage: String, responseHeaders: Map<String, List<String>>?) {
                    error.set("$statusCode $errorMessage"); done.countDown()
                }
            },
        )
        assertTrue(done.await(30, TimeUnit.SECONDS))
        assertEquals(null, error.get())
        assertEquals(3, Regex("data:").findAll(events).count())

        val saved = upload(executor, 1024 * 1024)
        val target = File(instrumentation.targetContext.cacheDir, "mtls-$label.bin").apply { delete() }
        val downloaded = AtomicReference<Pair<Int, Boolean>>()
        executor.downloadFile(
            RelayFileRequestProperties("$mrsA/api/files/download/stream/$saved", "/api/files/download/stream/$saved", target.absolutePath, null, linkedMapOf(), null),
            RelayStreamResponseListener { status, success, _, message, _ -> downloaded.set(status to success); if (!success) note("download: $message") },
        )
        assertEquals(200 to true, downloaded.get())
        assertEquals(1024L * 1024, target.length())
        note("$label: GET, POST, SSE (3 events), upload and download of 1 MiB passed on API ${Build.VERSION.SDK_INT}")
    }

    /** Uploads [size] bytes as one multipart file; returns the saved name. */
    private fun upload(executor: RelayStreamingExecutor, size: Int): String {
        val boundary = "mtls17367boundary"
        val head = "--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"mtls.bin\"\r\nContent-Type: application/octet-stream\r\n\r\n".toByteArray()
        val tail = "\r\n--$boundary--\r\n".toByteArray()
        val result = AtomicReference<Triple<Int, String?, String?>>()
        executor.uploadFile(
            RelayFileRequestProperties(
                "$mrsA/api/files/upload", "/api/files/upload", null,
                linkedMapOf("Content-Type" to "multipart/form-data; boundary=$boundary", "Content-Length" to (head.size + size + tail.size).toString()),
                null,
                RelayStreamCallback { out -> out.write(head); repeat(size / 65536) { out.write(ByteArray(65536)) }; out.write(tail) },
            ),
            RelayStreamResponseListener { status, _, response, message, _ -> result.set(Triple(status, response, message)) },
            null,
        )
        val (status, response, message) = result.get()
        assertEquals("upload: $message", 200, status)
        return JSONObject(response!!).getJSONObject("file").getString("savedFilename")
    }

    @Test
    fun a1_pkcs12IdentityReachesEveryPath() {
        needsMte()
        everyPath(RelayStreamingExecutor(components(identity("client"))), "A1")
    }

    @Test
    fun a3_androidKeyStoreIdentityReachesEveryPath() {
        needsMte()
        val alias = "mtls17367-a3"
        importToAndroidKeyStore(alias, "client")
        try {
            everyPath(RelayStreamingExecutor(components(RelayClientIdentity.androidKeyStore(alias))), "A3")
        } finally {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
        }
    }

    private fun importToAndroidKeyStore(alias: String, name: String) {
        val p12 = KeyStore.getInstance("PKCS12").apply { load(file("$name-3des.p12").inputStream(), password) }
        val source = p12.aliases().toList().first { p12.isKeyEntry(it) }
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        keyStore.setEntry(
            alias,
            KeyStore.PrivateKeyEntry(p12.getKey(source, password) as PrivateKey, p12.getCertificateChain(source)),
            KeyProtection.Builder(KeyProperties.PURPOSE_SIGN).setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256).build(),
        )
    }

    // ---- Refusals at discovery: no MTE needed ----

    @Test
    fun r1_noIdentityOnMrsAIsHandshakeRefused() {
        val c = components(null)
        val refused = failure<RelayClientCertificateException> { get(RelayStreamingExecutor(c), mrsA) }
        assertEquals("handshake_refused", refused.reason)
        assertEquals(-1, refused.statusCode)
        assertEquals("no pair attempted", 0, c.sessionManager.get(mrsA)?.pairCount() ?: 0)
        note("R1 API ${Build.VERSION.SDK_INT}: ${refused.message}")
    }

    @Test
    fun r2_noIdentityOnMrsBDottedNameIs484Required() {
        val refused = failure<RelayClientCertificateException> { get(RelayStreamingExecutor(components(null)), mrsB) }
        assertEquals("client_cert_required", refused.reason)
        assertEquals(484, refused.statusCode)
        note("R2 API ${Build.VERSION.SDK_INT}: ${refused.message}")
    }

    @Test
    fun r3_secondIdentityOnMrsBIs484Forbidden() {
        val refused = failure<RelayClientCertificateException> { get(RelayStreamingExecutor(components(identity("second"))), mrsB) }
        assertEquals("client_cert_forbidden", refused.reason)
        assertEquals(484, refused.statusCode)
        note("R3 API ${Build.VERSION.SDK_INT}: ${refused.message}")
    }

    @Test
    fun t1_anchorsConnectAndNoAnchorsIsUntrusted() {
        assertEquals(40, authenticate(components(identity("client")), mrsA).token.raw.size)
        val untrusted = failure<RelayServerCertificateUntrustedException> {
            get(RelayStreamingExecutor(components(identity("client"), anchors = null)), mrsA)
        }
        note("T1 API ${Build.VERSION.SDK_INT}: ${untrusted.message}")
    }

    @Test
    fun p1_pkcs12Forms() {
        for (form in listOf("client-3des.p12", "client-legacy.p12")) {
            RelayClientIdentity.pkcs12(file(form), password)
            note("P1 API ${Build.VERSION.SDK_INT}: $form loads")
        }
        val modern = runCatching { RelayClientIdentity.pkcs12(file("client.p12"), password) }
        note("P1 API ${Build.VERSION.SDK_INT}: client.p12 (OpenSSL 3 default) ${modern.fold({ "loads" }, { "fails: ${it.message}" })}")
        if (Build.VERSION.SDK_INT >= 35) assertTrue(modern.isSuccess)
        modern.exceptionOrNull()?.let { assertTrue(it.message!!.startsWith("Could not read the PKCS#12 data")) }
    }

    // ---- K1 and N1: the certificate request signal and no resumption, on Conscrypt ----

    @Test
    fun k1_certificateRequestSignalOnConscrypt() {
        val ca = HeldCertificate.Builder().certificateAuthority(0).build()
        val serverCert = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").signedBy(ca).build()
        val clientCert = HeldCertificate.Builder().commonName("k1").signedBy(ca).build()
        val serverCerts = HandshakeCertificates.Builder().heldCertificate(serverCert, ca.certificate).addTrustedCertificate(ca.certificate).build()
        val store = KeyStore.getInstance("PKCS12").apply { load(null, null) }
        store.setKeyEntry("k1", clientCert.keyPair.private, password, arrayOf(clientCert.certificate, ca.certificate))
        val bytes = java.io.ByteArrayOutputStream().also { store.store(it, password) }.toByteArray()
        val versions = if (Build.VERSION.SDK_INT >= 29) listOf(TlsVersion.TLS_1_2, TlsVersion.TLS_1_3) else listOf(TlsVersion.TLS_1_2)
        for (version in versions) {
            for (mode in listOf("none", "request")) {
                val server = MockWebServer()
                server.protocols = listOf(Protocol.HTTP_1_1)
                server.useHttps(serverCerts.sslSocketFactory(), false)
                if (mode == "request") server.requestClientAuth()
                server.enqueue(MockResponse().setBody("ok"))
                server.start(InetAddress.getByName("127.0.0.1"), 0)
                try {
                    val c = RelayComponents.create(
                        app(version = version), true, true,
                        RelayTlsOptions.Builder().clientIdentity(RelayClientIdentity.pkcs12(bytes, password))
                            .trustedCertificates(listOf(ca.certificate)).build(),
                    )
                    val http = c.tls!!.clients().controlPlane
                    val call = http.newCall(okhttp3.Request.Builder().url("https://127.0.0.1:${server.port}/").build())
                    c.tls!!.execute(call, c.tls!!.clients()).use { assertEquals(200, it.code); assertEquals(version, it.handshake!!.tlsVersion) }
                    val record = lastRecord(c, "127.0.0.1", server.port)
                    assertEquals("$version $mode", mode == "request", record.certificateRequested)
                    if (mode == "request") assertTrue(record.aliasReturned)
                } finally {
                    server.shutdown()
                }
            }
        }
        val tls12 = components(null, client = app(version = TlsVersion.TLS_1_2))
        val refused = failure<RelayClientCertificateException> { get(RelayStreamingExecutor(tls12), mrsA) }
        assertEquals("handshake_refused", refused.reason)
        note("K1 API ${Build.VERSION.SDK_INT}: request recorded under $versions; MRS A TLS 1.2 no identity: ${refused.message}")
    }

    @Test
    fun n1_everyNewConnectionIsAFullHandshakeAgainstGo() {
        val client = app()
        val c = components(identity("client"), client = client)
        authenticate(c, mrsA)
        val first = lastRecord(c, "10.0.2.2", 8443)
        client.connectionPool.evictAll()
        authenticate(c, mrsA)
        val second = lastRecord(c, "10.0.2.2", 8443)
        assertNotSame(first, second)
        assertTrue("both handshakes carried a CertificateRequest", first.certificateRequested && second.certificateRequested)
        note("N1 API ${Build.VERSION.SDK_INT}: two connections, two CertificateRequests, no resumption")
    }

    // ---- M1r: a refusal while the client streams slowly, on Conscrypt ----

    @Test
    fun m1r_refusedLeafWhileStreamingSlowlyIsHandshakeRefused() {
        val ca = HeldCertificate.Builder().certificateAuthority(0).build()
        val serverCert = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").signedBy(ca).build()
        val clientCert = HeldCertificate.Builder().commonName("m1r").signedBy(ca).build()
        val serverCerts = HandshakeCertificates.Builder().heldCertificate(serverCert, ca.certificate).build()
        val verifications = AtomicInteger()
        val refusing = object : X509ExtendedTrustManager() {
            private fun refuse(): Nothing {
                verifications.incrementAndGet()
                throw CertificateException("M1r refuses every client leaf")
            }
            override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = refuse()
            override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String, socket: Socket?) = refuse()
            override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String, engine: SSLEngine?) = refuse()
            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) = refuse()
            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String, socket: Socket?) = refuse()
            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String, engine: SSLEngine?) = refuse()
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf(ca.certificate)
        }
        val serverContext = SSLContext.getInstance("TLS").apply { init(arrayOf(serverCerts.keyManager), arrayOf(refusing), null) }
        val store = KeyStore.getInstance("PKCS12").apply { load(null, null) }
        store.setKeyEntry("m1r", clientCert.keyPair.private, password, arrayOf(clientCert.certificate, ca.certificate))
        val bytes = java.io.ByteArrayOutputStream().also { store.store(it, password) }.toByteArray()
        val server = MockWebServer()
        server.protocols = listOf(Protocol.HTTP_1_1)
        server.useHttps(serverContext.socketFactory, false)
        server.requireClientAuth()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            val c = components(RelayClientIdentity.pkcs12(bytes, password), anchors = listOf(ca.certificate))
            val transport = OkHttpRelayTransport(RelayHttp.streaming(c.tls!!))
            val total = 30 * 1024
            val started = System.nanoTime()
            val failure = failure<RelayTlsFailure> {
                transport.executeStreaming(
                    RelayStreamingTransportRequest(
                        origin = "https://127.0.0.1:${server.port}",
                        route = "/upload",
                        contentLength = total.toLong(),
                        headers = emptyMap(),
                        bodyWriter = { out ->
                            repeat(total / 1024) {
                                out.write(ByteArray(1024))
                                out.flush()
                                Thread.sleep(1_000)
                            }
                        },
                    ),
                )
            }
            val record = lastRecord(c, "127.0.0.1", server.port)
            val sinceRequest = (System.nanoTime() - record.certificateRequestedAtNanos) / 1_000_000
            val refused = failure.publicException as RelayClientCertificateException
            assertEquals("handshake_refused", refused.reason)
            assertTrue("inside the 10 s window: $sinceRequest ms", sinceRequest < 10_000)
            assertEquals("one refused handshake, no retry of the one-shot body", 1, verifications.get())
            note("M1r API ${Build.VERSION.SDK_INT}: handshake_refused $sinceRequest ms after the certificate request, " +
                "${(System.nanoTime() - started) / 1_000_000} ms after the call began; cause ${refused.cause}")
        } finally {
            server.shutdown()
        }
    }

    // ---- R6 of round 3: openEventStream's onFailure on the real singleton ----

    @Test
    fun r6_openEventStreamHandsNoReplyKindsToOnFailure() {
        needsMte()
        val relay = Relay.getInstance(
            instrumentation.targetContext, app(), true,
            RelayTlsOptions.Builder().clientIdentity(null).trustedCertificates(listOf(labCa)).build(),
        )
        val request = okhttp3.Request.Builder().url("$mrsA/sse/counter").build()

        val failed = LinkedBlockingQueue<Pair<String, Throwable>>()
        val handle = relay.openEventStream(request, onData = { _, _ -> }, onFailure = { id, cause -> failed.put(id to cause) })
        val (id, cause) = requireNotNull(failed.poll(30, TimeUnit.SECONDS)) { "no onFailure within 30 s" }
        assertEquals(handle.streamId, id)
        assertEquals("handshake_refused", (cause as RelayClientCertificateException).reason)

        val errors = LinkedBlockingQueue<Pair<Int, String>>()
        relay.openEventStream(request, onData = { _, _ -> }, onError = { _, status, message, _ -> errors.put(status to message) })
        val (status, message) = requireNotNull(errors.poll(30, TimeUnit.SECONDS)) { "no onError within 30 s" }
        assertEquals(-1, status)
        assertTrue(message, message.startsWith("handshake_refused"))
        note("R6 API ${Build.VERSION.SDK_INT}: onFailure got ${cause.javaClass.simpleName}; the default reached onError($status)")
    }

    // ---- U1 ----

    @Test
    fun u1_deletedAndroidKeyStoreAliasIsUnavailable() {
        needsMte()
        val alias = "mtls17367-u1"
        importToAndroidKeyStore(alias, "client")
        val c = components(RelayClientIdentity.androidKeyStore(alias))
        val executor = RelayStreamingExecutor(c)
        assertEquals(200, get(executor, mrsA).statusCode)
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
        val pairs = c.sessionManager.get(mrsA)!!.availableRuntimePairCount()
        val unavailable = failure<RelayClientIdentityUnavailableException> { get(executor, mrsA) }
        assertTrue(unavailable.message!!.contains(alias))
        assertEquals("no pair leased or spent", pairs, c.sessionManager.get(mrsA)!!.availableRuntimePairCount())
        assertFalse(c.sessionLifecycleManager.isStopped(mrsA))
        assertTrue(c.sessionLifecycleManager.describeKeepAlive(mrsA).contains("Loop active: true"))
        note("U1: ${unavailable.message}")
    }

    // ---- The order rules on the real singleton ----

    @Test
    fun o1_getInstanceComparesTrustOnly() {
        needsMte()
        val context = instrumentation.targetContext
        val relay = Relay.getInstance(context, app(), true, RelayTlsOptions.Builder().clientIdentity(identity("client")).trustedCertificates(listOf(labCa)).build())
        val again = Relay.getInstance(context, null, true, RelayTlsOptions.Builder().clientIdentity(identity("second")).trustedCertificates(listOf(labCa)).build())
        assertTrue(relay === again)
        val other = runCatching { Relay.getInstance(context, null, true, RelayTlsOptions.Builder().build()) }
        assertEquals(
            "Relay is already initialized with other trusted certificates. Pass the same trustedCertificates, or build the client once.",
            (other.exceptionOrNull() as IllegalStateException).message,
        )
    }

    // ---- Rows with the host driver ----

    @Test
    fun r4r6_revokedIdentityStopsBackgroundTraffic() {
        assumeTrue("needs rows.sh; pass mtlsLabRows=r4r6", arguments.getString("mtlsLabRows") == "r4r6")
        needsMte()
        val c = components(identity("revocable"))
        c.sessionLifecycleManager.updateSettings(mrsA, RelayClientSettings.Builder().setKeepAliveIntervalSeconds(60).build())
        val executor = RelayStreamingExecutor(c)
        try {
            assertEquals(200, get(executor, mrsA).statusCode)
            val ended = CountDownLatch(1)
            val sseEnd = AtomicReference<String>()
            val events = AtomicInteger()
            // The executor runs a stream on the calling thread, as Relay.startEventStream's own thread does.
            Thread {
                executor.streamServerSentEvents(
                    executor.beginOperation(), "$mrsA/sse/counter?events=1000&intervalMs=1000", "/sse/counter?events=1000&intervalMs=1000",
                    null, emptyMap(), null,
                    object : RelaySseListener {
                        override fun onOpened(streamId: String, statusCode: Int, responseHeaders: Map<String, List<String>>) {}
                        override fun onData(streamId: String, data: ByteArray) { events.incrementAndGet() }
                        override fun onCompleted(streamId: String) { sseEnd.set("completed"); ended.countDown() }
                        override fun onCancelled(streamId: String) { sseEnd.set("cancelled"); ended.countDown() }
                        override fun onError(streamId: String, statusCode: Int, errorMessage: String, responseHeaders: Map<String, List<String>>?) {
                            sseEnd.set("error $statusCode $errorMessage"); ended.countDown()
                        }
                    },
                )
            }.start()
            Thread.sleep(3_000)
            assertTrue("the stream is delivering", events.get() > 0)
            step("REVOKE")
            assertTrue("the SIGHUP swap ends the open stream within 60 s", ended.await(60, TimeUnit.SECONDS))
            note("R4: the open SSE ended after ${events.get()} events: ${sseEnd.get()}")
            assertTrue(sseEnd.get()!!.startsWith("error -1"))

            val refused = failure<RelayClientCertificateException> { get(executor, mrsA) }
            assertEquals("handshake_refused", refused.reason)
            note("R4: next GET ${refused.message}")
            assertTrue(c.sessionLifecycleManager.isStopped(mrsA))

            step("R6_IDLE_BEGIN")
            Thread.sleep(70_000)
            step("R6_IDLE_END")
            step("R6_CALL_BEGIN")
            Thread.sleep(2_000)
            val again = failure<RelayClientCertificateException> { get(executor, mrsA) }
            note("R6: the app's call ${again.reason}: ${again.message}")
            Thread.sleep(10_000)
            step("R6_CALL_END")
        } finally {
            step("RESET")
            step("END")
        }
    }

    @Test
    fun r5_rotationReachesTheServerWithNoErrorForTheApp() {
        needsMte()
        val c = components(identity("client"))
        val executor = RelayStreamingExecutor(c)
        assertEquals(200, get(executor, mrsA).statusCode)
        val driven = arguments.getString("mtlsLabRows") == "r5"
        try {
            if (driven) { step("R5_BEGIN"); Thread.sleep(2_000) }
            c.setClientIdentity(identity("second"))
            val echoed = get(executor, mrsA)
            assertEquals("no error reaches the app", 200, echoed.statusCode)
            val headers = JSONObject(echoed.headers.entries.first { it.key.equals("X-Echo-Headers", true) }.value)
            val clientCert = headers.getString("Client-Cert").trim(':')
            val second = CertificateFactory.getInstance("X.509").generateCertificate(file("second.crt").inputStream()) as X509Certificate
            assertTrue("Client-Cert is second.crt", Base64.decode(clientCert, Base64.DEFAULT).contentEquals(second.encoded))
            upload(executor, 1024 * 1024)
            note("R5: GET after setClientIdentity(second) 200, Client-Cert = second.crt, 1 MiB upload 200")
            if (driven) { Thread.sleep(2_000); step("R5_END") }
        } finally {
            if (driven) step("END")
        }
    }

    @Test
    fun r4b_expiredLeafOnAWarmConnectionIs484AuthzRevoked() {
        val name = arguments.getString("mtlsLabShort")
        assumeTrue("issue one with short.sh and pass mtlsLabShort=<name>", name != null)
        needsMte()
        val leaf = CertificateFactory.getInstance("X.509").generateCertificate(file("$name.crt").inputStream()) as X509Certificate
        val connects = AtomicInteger()
        val c = components(identity(name!!), client = app(listener = object : EventListener() {
            override fun connectStart(call: Call, inetSocketAddress: java.net.InetSocketAddress, proxy: java.net.Proxy) {
                connects.incrementAndGet()
            }
        }))
        val executor = RelayStreamingExecutor(c)
        val deadline = leaf.notAfter.time + 120_000
        while (System.currentTimeMillis() < deadline) {
            val before = connects.get()
            val result = runCatching { get(executor, mrsA) }
            val opened = connects.get() > before
            val response = result.getOrNull()
            if (response != null && response.statusCode == 200) {
                Thread.sleep(10_000)
                continue
            }
            if (response != null) {
                val error = response.headers.entries.firstOrNull { it.key.equals("X-MTE-Relay-Error", true) }?.value
                note("R4b: ${response.statusCode} $error on a warm connection (new connection: $opened), ${String(response.payload).take(120)}")
                assertEquals(484, response.statusCode)
                assertEquals("484 authz_revoked", error)
                assertFalse("the warm connection served it", opened)
                return
            }
            val failure = result.exceptionOrNull()
            note("R4b: ${failure} (new connection: $opened)")
            if (failure is RelayClientCertificateException && failure.reason == "handshake_refused" && opened) {
                fail("R4b: the minute sweep closed the warm connection first, so the call got handshake_refused; run the row once more")
            }
            throw AssertionError("R4b: unexpected $failure", failure)
        }
        fail("R4b: no refusal within 120 s after notAfter")
    }

    private companion object {
        const val TAG = "MtlsLab"
    }
}
