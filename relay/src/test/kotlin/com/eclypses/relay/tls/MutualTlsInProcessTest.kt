package com.eclypses.relay.tls

import com.eclypses.relay.RelayClientCertificateException
import com.eclypses.relay.RelayClientIdentity
import com.eclypses.relay.RelayClientIdentityUnavailableException
import com.eclypses.relay.RelayServerCertificateUntrustedException
import com.eclypses.relay.streaming.RelayStreamingExecutor
import com.eclypses.relay.transport.OkHttpRelayTransport
import com.eclypses.relay.transport.RelayHttp
import com.eclypses.relay.transport.RelayStreamingTransportRequest
import com.eclypses.relay.transport.RelayTlsErrors
import com.eclypses.relay.transport.RelayTlsFailure
import com.eclypses.relay.transport.RelayTlsState
import com.eclypses.relay.transport.RelayTransport
import com.eclypses.relay.transport.RelayTransportRequest
import com.eclypses.relay.transport.RelayTransportResponse
import java.io.InputStream
import java.net.InetAddress
import java.security.cert.X509Certificate
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertTrue
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.TlsVersion
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * The Android rows that run against an in process TLS server under SunJSSE: identity presented, R1 shape,
 * refused and foreign identities, T1, K1, N0, N1, rotation, M1, M1r, R5 (unoffered key type) and U1.
 */
class MutualTlsInProcessTest {
    private val servers = ArrayList<TlsTestPki.TlsServer>()

    @AfterEach
    fun stop() = servers.forEach { it.mock.shutdown() }

    private fun server(
        clientAuth: String = "require",
        refuse: Set<X509Certificate> = emptySet(),
        withoutKeyTypes: Set<String> = emptySet(),
        vararg responses: MockResponse,
    ): TlsTestPki.TlsServer {
        val server = TlsTestPki.server(refuse = refuse, withoutKeyTypes = withoutKeyTypes)
        when (clientAuth) {
            "require" -> server.mock.requireClientAuth()
            "request" -> server.mock.requestClientAuth()
            else -> server.mock.noClientAuth()
        }
        responses.forEach(server.mock::enqueue)
        server.mock.start(InetAddress.getByName("127.0.0.1"), 0)
        servers += server
        return server
    }

    private fun url(server: TlsTestPki.TlsServer, path: String = "/") = "https://127.0.0.1:${server.mock.port}$path"

    private fun state(
        identity: RelayClientIdentity?,
        anchors: List<X509Certificate>? = listOf(TlsTestPki.ca.certificate),
        app: OkHttpClient = OkHttpClient(),
    ) = RelayTlsState(TlsTestPki.options(identity, anchors), app, app)

    private fun get(tls: RelayTlsState, url: String): Response =
        RelayHttp.controlPlane(tls).execute(Request.Builder().url(url).build())

    private fun record(tls: RelayTlsState, server: TlsTestPki.TlsServer): HandshakeRecord =
        assertNotNull(tls.clients().generation.factory.lastRecord("127.0.0.1", server.mock.port, 0))

    private fun refusal(block: () -> Unit): RelayClientCertificateException {
        val failure = assertFailsWith<RelayTlsFailure> { block() }
        assertTrue(RelayTlsErrors.isStopKind(failure))
        return assertIs(failure.publicException)
    }

    private fun versionOnly(version: TlsVersion) = OkHttpClient.Builder()
        .connectionSpecs(listOf(ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS).tlsVersions(version).build()))
        .build()

    private fun ok() = MockResponse().setBody("ok")

    @Test
    fun `the identity is presented when the server asks`() {
        val server = server(responses = arrayOf(ok()))
        val tls = state(TlsTestPki.identity(TlsTestPki.client))
        get(tls, url(server)).use { assertEquals(200, it.code) }
        assertEquals(TlsTestPki.client.certificate, server.mock.takeRequest().handshake!!.peerCertificates[0])
        val record = record(tls, server)
        assertTrue(record.certificateRequested && record.aliasReturned && !record.keyTypeRefused)
    }

    @Test
    fun `R1 shape no identity against a server that requires one is handshake_refused with status -1`() {
        val server = server()
        val refused = refusal { get(state(null), url(server)).close() }
        assertEquals(RelayClientCertificateException.HANDSHAKE_REFUSED, refused.reason)
        assertEquals(-1, refused.statusCode)
        assertTrue(refused.message!!.contains("No client identity is set"), refused.message)
        assertEquals(0, server.mock.requestCount)
    }

    @Test
    fun `an identity the server refuses is handshake_refused`() {
        val server = server(refuse = setOf(TlsTestPki.client.certificate))
        val refused = refusal { get(state(TlsTestPki.identity(TlsTestPki.client)), url(server)).close() }
        assertEquals(RelayClientCertificateException.HANDSHAKE_REFUSED, refused.reason)
        assertEquals(TlsTestPki.client.certificate, server.trust.leaves.single())
    }

    @Test
    fun `an identity from another CA is handshake_refused`() {
        val server = server()
        val identity = TlsTestPki.identity(TlsTestPki.otherCaClient, TlsTestPki.otherCa)
        assertEquals(RelayClientCertificateException.HANDSHAKE_REFUSED, refusal { get(state(identity), url(server)).close() }.reason)
    }

    @Test
    fun `T1 the anchors alone connect, and without them the server is untrusted, not a refusal`() {
        val server = server(responses = arrayOf(ok()))
        get(state(TlsTestPki.identity(TlsTestPki.client)), url(server)).use { assertEquals(200, it.code) }
        val failure = assertFailsWith<RelayTlsFailure> {
            get(state(TlsTestPki.identity(TlsTestPki.client), anchors = null), url(server)).close()
        }
        assertIs<RelayServerCertificateUntrustedException>(failure.publicException)
        assertTrue(RelayTlsErrors.isStopKind(failure))
    }

    @Test
    fun `K1 the certificate request is recorded under TLS 1_2 and 1_3, and only when the server asks`() {
        for (version in listOf(TlsVersion.TLS_1_2, TlsVersion.TLS_1_3)) {
            val app = versionOnly(version)
            val identity = TlsTestPki.identity(TlsTestPki.client)

            val none = server(clientAuth = "none", responses = arrayOf(ok()))
            val quiet = state(identity, app = app)
            get(quiet, url(none)).use { assertEquals(version, it.handshake!!.tlsVersion) }
            assertFalse(record(quiet, none).certificateRequested, "$version, no request")

            val asking = server(clientAuth = "request", responses = arrayOf(ok(), ok()))
            val withIdentity = state(identity, app = app)
            get(withIdentity, url(asking)).use { assertEquals(200, it.code) }
            assertTrue(record(withIdentity, asking).certificateRequested, "$version, request, identity")
            val without = state(null, app = app)
            get(without, url(asking)).use { assertEquals(200, it.code) }
            assertTrue(record(without, asking).certificateRequested, "$version, request, no identity")
        }
        val tls12 = server()
        val refused = refusal { get(state(null, app = versionOnly(TlsVersion.TLS_1_2)), url(tls12)).close() }
        assertEquals(RelayClientCertificateException.HANDSHAKE_REFUSED, refused.reason, "a TLS 1.2 refusal inside the handshake")
    }

    @Test
    fun `N0 the in process server resumes a shared client context, so N1 and rotation are decisive`() {
        val server = server(responses = arrayOf(ok().addHeader("Connection", "close"), ok().addHeader("Connection", "close")))
        val shared = HandshakeCertificates.Builder()
            .heldCertificate(TlsTestPki.client, TlsTestPki.ca.certificate)
            .addTrustedCertificate(TlsTestPki.ca.certificate)
            .build()
        val client = OkHttpClient.Builder().sslSocketFactory(shared.sslSocketFactory(), shared.trustManager).build()
        repeat(2) { client.newCall(Request.Builder().url(url(server)).build()).execute().use { assertEquals(200, it.code) } }
        assertEquals(2, server.mock.requestCount)
        assertEquals(1, server.trust.verifications.get(), "one full handshake and one resumed: the server resumes")
    }

    @Test
    fun `N1 every new connection of the library makes a full handshake`() {
        val server = server(responses = arrayOf(ok().addHeader("Connection", "close"), ok().addHeader("Connection", "close")))
        val tls = state(TlsTestPki.identity(TlsTestPki.client))
        get(tls, url(server)).use { assertEquals(200, it.code) }
        val first = record(tls, server)
        get(tls, url(server)).use { assertEquals(200, it.code) }
        val second = record(tls, server)
        assertNotSame(first, second)
        assertTrue(first.certificateRequested && second.certificateRequested)
        assertEquals(2, server.trust.verifications.get(), "no resumption: the server verified the certificate twice")
    }

    @Test
    fun `rotation the next call presents the new identity on a new connection, with no evictAll`() {
        val server = server(responses = arrayOf(ok(), ok(), ok()))
        val tls = state(TlsTestPki.identity(TlsTestPki.client))
        get(tls, url(server)).use { it.body!!.string() }
        get(tls, url(server)).use { it.body!!.string() }
        val firstConnection = server.mock.takeRequest()
        val pooled = server.mock.takeRequest()
        assertEquals(1, pooled.sequenceNumber, "the same identity reuses its pooled connection")
        assertTrue(tls.setIdentity(TlsTestPki.identity(TlsTestPki.second)))
        assertFalse(tls.setIdentity(TlsTestPki.identity(TlsTestPki.second)), "an equal identity is a no-op")
        get(tls, url(server)).use { assertEquals(200, it.code) }
        val rotated = server.mock.takeRequest()
        assertEquals(TlsTestPki.client.certificate, firstConnection.handshake!!.peerCertificates[0])
        assertEquals(0, rotated.sequenceNumber, "a new connection")
        assertEquals(TlsTestPki.second.certificate, rotated.handshake!!.peerCertificates[0])
    }

    @Test
    fun `M1 a drop more than ten seconds into an upload on a connection the call opened is a network error and stops nothing`() {
        val drop = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_DURING_REQUEST_BODY)
        val server = server(responses = arrayOf(drop))
        val tls = state(TlsTestPki.identity(TlsTestPki.client))
        val slowUpload = SlowUploadTransport(OkHttpRelayTransport(RelayHttp.streaming(tls)), totalBytes = 30 * 1024)
        val origin = url(server).trimEnd('/')
        val controlPlane = FakeControlPlane()
        val (sessions, lifecycle) = testLifecycle(controlPlane, origin, pairs = 2)
        lifecycle.ensureReady(origin)
        val executor = RelayStreamingExecutor(sessions, lifecycle, slowUpload)

        val started = System.nanoTime()
        val failure = assertFailsWith<Throwable> {
            executor.executeBuffered("$origin/upload", "/upload", null, "POST", ByteArray(16), emptyMap(), null)
        }
        val seconds = (System.nanoTime() - started) / 1_000_000_000
        assertTrue(seconds >= 11, "the drop came ${seconds}s in")
        assertFalse(RelayTlsErrors.isStopKind(failure), "not a refusal: $failure")
        assertFalse(failure is RelayClientCertificateException, failure.toString())
        assertFalse(lifecycle.isStopped(origin))
        assertTrue(lifecycle.describeKeepAlive(origin).contains("Loop active: true"))
        assertTrue(eventually { controlPlane.pairCalls.get() == 2 }, "the refill still runs")
    }

    @Test
    fun `M1r a server that refuses the leaf while the client streams slowly is handshake_refused in one handshake`() {
        val server = server(refuse = setOf(TlsTestPki.client.certificate))
        val tls = state(TlsTestPki.identity(TlsTestPki.client))
        val slowUpload = SlowUploadTransport(OkHttpRelayTransport(RelayHttp.streaming(tls)), totalBytes = 30 * 1024)
        val origin = url(server).trimEnd('/')
        val (sessions, lifecycle) = testLifecycle(FakeControlPlane(), origin, pairs = 2)
        lifecycle.ensureReady(origin)
        val executor = RelayStreamingExecutor(sessions, lifecycle, slowUpload)

        val refused = assertFailsWith<RelayClientCertificateException> {
            executor.executeBuffered("$origin/upload", "/upload", null, "POST", ByteArray(16), emptyMap(), null)
        }
        val elapsedMillis = (System.nanoTime() - record(tls, server).certificateRequestedAtNanos) / 1_000_000
        println("M1r: handshake_refused $elapsedMillis ms after the certificate request; cause ${refused.cause}")
        assertEquals(RelayClientCertificateException.HANDSHAKE_REFUSED, refused.reason)
        assertTrue(elapsedMillis < 10_000, "inside the window: $elapsedMillis ms")
        assertEquals(1, server.trust.verifications.get(), "one refused handshake, no retry of the one-shot body")
        assertTrue(lifecycle.isStopped(origin))
        assertFalse(lifecycle.loopActive(origin))
    }

    @Test
    fun `R5 an identity of a key type the server does not ask for is never sent as an empty certificate`() {
        val noEdDsa = setOf("EdDSA", "Ed25519", "Ed448")
        for (version in listOf(TlsVersion.TLS_1_2, TlsVersion.TLS_1_3)) {
            val server = server(clientAuth = "request", withoutKeyTypes = noEdDsa, responses = arrayOf(ok()))
            val tls = state(TlsTestPki.identity(TlsTestPki.edClient), app = versionOnly(version))
            repeat(2) { attempt ->
                val refused = refusal { get(tls, url(server)).close() }
                assertEquals(RelayClientCertificateException.HANDSHAKE_REFUSED, refused.reason)
                assertEquals(-1, refused.statusCode)
                assertTrue(refused.message!!.contains("no key type it accepts fits"), refused.message)
                val record = record(tls, server)
                assertTrue(record.certificateRequested && record.keyTypeRefused, "$version attempt $attempt")
            }
            assertEquals(0, server.mock.requestCount, "$version: nothing went out over a connection with no certificate")
            get(state(TlsTestPki.identity(TlsTestPki.client), app = versionOnly(version)), url(server)).use {
                assertEquals(200, it.code, "$version: an EC identity on the same server")
            }
        }
    }

    @Test
    fun `U1 an identity that cannot be loaded fails before a pair is leased and before the server sees anything`() {
        val server = server(responses = arrayOf(ok()))
        val unavailable = state(RelayClientIdentity.androidKeyStore("u1-alias"))

        val atSocket = assertFailsWith<RelayTlsFailure> { get(unavailable, url(server)).close() }
        val typed = assertIs<RelayClientIdentityUnavailableException>(atSocket.publicException)
        assertTrue(typed.message!!.contains("u1-alias"), typed.message)
        assertFalse(RelayTlsErrors.isStopKind(atSocket))

        val origin = url(server).trimEnd('/')
        val controlPlane = FakeControlPlane()
        val (sessions, lifecycle) = testLifecycle(controlPlane, origin, resolveIdentity = { unavailable.resolveCurrent() })
        lifecycle.ensureReady(origin)
        val pairs = sessions.get(origin)!!.availableRuntimePairCount()
        val executor = RelayStreamingExecutor(sessions, lifecycle, OkHttpRelayTransport(RelayHttp.streaming(unavailable)))
        val early = assertFailsWith<RelayClientIdentityUnavailableException> {
            executor.executeBuffered("$origin/echo", "/echo", null, "GET", ByteArray(0), emptyMap(), null)
        }
        assertTrue(early.message!!.contains("u1-alias"))
        assertEquals(0, server.mock.requestCount, "nothing reached the server")
        assertEquals(pairs, sessions.get(origin)!!.availableRuntimePairCount(), "no pair was leased or spent")
        assertFalse(lifecycle.isStopped(origin))
        assertTrue(lifecycle.describeKeepAlive(origin).contains("Loop active: true"))
    }

    /** Sends the frame POST as a fixed length body written at 1 KiB a second, through the real TLS transport. */
    private class SlowUploadTransport(private val real: OkHttpRelayTransport, private val totalBytes: Int) : RelayTransport {
        override fun execute(request: RelayTransportRequest) = throw UnsupportedOperationException()

        override fun executeDownloadStreaming(
            request: RelayTransportRequest,
            responseBodyHandler: (Int, Map<String, String>, InputStream) -> RelayTransportResponse,
        ): RelayTransportResponse = real.executeStreaming(
            RelayStreamingTransportRequest(
                origin = request.origin,
                route = request.route,
                contentLength = totalBytes.toLong(),
                headers = request.headers,
                bodyWriter = { out ->
                    repeat(totalBytes / 1024) {
                        out.write(ByteArray(1024))
                        out.flush()
                        Thread.sleep(1_000)
                    }
                },
            ),
        )
    }
}
