package com.eclypses.relay.tls

import com.eclypses.mte.wire.DataPlaintext
import com.eclypses.mte.wire.Envelope
import com.eclypses.mte.wire.ErrorFrame
import com.eclypses.mte.wire.Json
import com.eclypses.mte.wire.JsonNumber
import com.eclypses.mte.wire.JsonObject
import com.eclypses.mte.wire.JsonValue
import com.eclypses.mte.wire.Kind
import com.eclypses.mte.wire.RelayError
import com.eclypses.mte.wire.ResponseFrame
import com.eclypses.relay.RelayClientCertificateException
import com.eclypses.relay.RelayClientIdentityUnavailableException
import com.eclypses.relay.RelayFileRequestProperties
import com.eclypses.relay.RelaySseListener
import com.eclypses.relay.RelayServerCertificateUntrustedException
import com.eclypses.relay.RelayStreamCallback
import com.eclypses.relay.RelayStreamResponseListener
import com.eclypses.relay.session.RelayControlPlaneException
import com.eclypses.relay.streaming.RelayStreamingExecutor
import com.eclypses.relay.transport.RelayPassThroughRequest
import com.eclypses.relay.transport.RelayStreamingTransportRequest
import com.eclypses.relay.transport.RelayTlsFailure
import com.eclypses.relay.transport.RelayTransport
import com.eclypses.relay.transport.RelayTransportRequest
import com.eclypses.relay.transport.RelayTransportResponse
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

/** The stop rules, rotation repair and the listener carriers, over fake transports and a fake control plane. */
class TlsStopAndCarriersTest {
    private val origin = "https://relay.example"

    private fun handshakeRefused() = RelayTlsFailure(
        RelayClientCertificateException("handshake_refused", -1, "", "handshake_refused: test", IOException("alert")),
    )

    private fun untrusted() = RelayTlsFailure(RelayServerCertificateUntrustedException("untrusted", IOException("pkix")))

    private fun controlPlane484(reason: String) = RelayControlPlaneException(
        RelayError(484, reason, ""), 484, "auth failed with 484 $reason (stop)", "the relay said no",
    )

    /** Answers every frame POST with [status] from the relay, or with a framed 200 from the origin. */
    private class ScriptedTransport : RelayTransport {
        val calls = AtomicInteger()

        @Volatile
        var failWith: Throwable? = null

        @Volatile
        var refusal: Pair<String, String>? = null

        override fun execute(request: RelayTransportRequest) = throw UnsupportedOperationException()

        override fun executeDownloadStreaming(
            request: RelayTransportRequest,
            responseBodyHandler: (Int, Map<String, String>, InputStream) -> RelayTransportResponse,
        ): RelayTransportResponse {
            calls.incrementAndGet()
            failWith?.let { throw it }
            refusal?.let { (reason, message) ->
                val payload = ErrorFrame(484, reason, message).toByteArray()
                val body = Envelope(Kind.ERROR, 0, payload.size.toLong()).toByteArray() + payload
                return responseBodyHandler(484, mapOf(RelayError.HEADER to "484 $reason"), body.inputStream())
            }
            return responseBodyHandler(200, emptyMap(), framed200("hello").inputStream())
        }

        override fun executePassThrough(request: RelayPassThroughRequest): RelayTransportResponse {
            calls.incrementAndGet()
            refusal?.let { (reason, _) -> return RelayTransportResponse(484, ByteArray(0), mapOf(RelayError.HEADER to "484 $reason")) }
            return RelayTransportResponse(200, "ok".toByteArray(), emptyMap())
        }

        override fun executeStreaming(request: RelayStreamingTransportRequest): RelayTransportResponse {
            calls.incrementAndGet()
            failWith?.let { throw it }
            request.bodyWriter(ByteArrayOutputStream())
            refusal?.let { (reason, message) ->
                val payload = ErrorFrame(484, reason, message).toByteArray()
                return RelayTransportResponse(484, Envelope(Kind.ERROR, 0, payload.size.toLong()).toByteArray() + payload, mapOf(RelayError.HEADER to "484 $reason"))
            }
            return RelayTransportResponse(200, framed200("stored"), emptyMap())
        }

        private fun framed200(body: String): ByteArray {
            val members = LinkedHashMap<String, JsonValue>()
            members["v"] = JsonNumber("2")
            members["status"] = JsonNumber("200")
            val metadata = Json.canonical(JsonObject(members)).toByteArray(Charsets.UTF_8)
            val response = ResponseFrame(200, metadata).toByteArray()
            val data = DataPlaintext.build(Envelope.FLAG_END, body.toByteArray())
            return Envelope(Kind.RESPONSE, 0, response.size.toLong()).toByteArray() + response +
                Envelope(Kind.DATA, Envelope.FLAG_END, data.size.toLong()).toByteArray() + data
        }
    }

    private class Fixture(
        pairs: Int = 2,
        identityKey: () -> String? = { null },
        clockMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    ) {
        val origin = "https://relay.example"
        val controlPlane = FakeControlPlane()
        val scheduler = TickScheduler()
        val sessions: com.eclypses.relay.session.RelaySessionManager
        val lifecycle: com.eclypses.relay.session.RelaySessionLifecycleManager
        val transport = ScriptedTransport()
        val executor: RelayStreamingExecutor

        init {
            val (s, l) = testLifecycle(
                controlPlane, origin, pairs = pairs, identityKey = identityKey, scheduler = scheduler, clockMillis = clockMillis,
            )
            sessions = s
            lifecycle = l
            executor = RelayStreamingExecutor(sessions, lifecycle, transport)
        }

        fun get() = executor.executeBuffered("$origin/echo", "/echo", null, "GET", ByteArray(0), emptyMap(), null)

        fun freePairs() = sessions.get(origin)!!.availableRuntimePairCount()

        /** Every request that would carry a handshake: auths, pairs, keep-alives and frame POSTs. */
        fun attempts() = controlPlane.authenticateCalls.get() + controlPlane.pairCalls.get() +
            controlPlane.keepAliveCalls.get() + transport.calls.get()

        /** Tokens that age at once: issued at 0 against a 100 second maximum age. */
        fun agingTokens() {
            controlPlane.discovery = com.eclypses.relay.session.testDiscovery(""","tokenMaxAgeSeconds":100""")
            controlPlane.issuedAtSeconds = 0
        }

        /** One call, then the background refill it starts, so nothing else is in flight. */
        fun warm() {
            get()
            assertTrue(eventually { freePairs() == 3 })
        }
    }

    private class SseRecorder : RelaySseListener {
        val error = AtomicReference<Triple<Int, String, Map<String, List<String>>?>>()
        val failure = AtomicReference<Throwable>()
        val opened = AtomicInteger()
        override fun onOpened(streamId: String, statusCode: Int, responseHeaders: Map<String, List<String>>) { opened.incrementAndGet() }
        override fun onData(streamId: String, data: ByteArray) {}
        override fun onCompleted(streamId: String) {}
        override fun onCancelled(streamId: String) {}
        override fun onError(streamId: String, statusCode: Int, errorMessage: String, responseHeaders: Map<String, List<String>>?) {
            error.set(Triple(statusCode, errorMessage, responseHeaders))
        }
        override fun onFailure(streamId: String, cause: Throwable) { failure.set(cause) }
    }

    private class StreamRecorder : RelayStreamResponseListener {
        val response = AtomicReference<Triple<Int, String?, Map<String, List<String>>?>>()
        val failure = AtomicReference<Throwable>()
        override fun relayStreamResponse(statusCode: Int, success: Boolean, responseStr: String?, errorMessage: String?, responseHeaders: Map<String, List<String>>?) {
            response.set(Triple(statusCode, errorMessage, responseHeaders))
        }
        override fun onFailure(cause: Throwable) { failure.set(cause) }
    }

    private fun sse(f: Fixture): SseRecorder = SseRecorder().also {
        f.executor.streamServerSentEvents(f.executor.beginOperation(), "${f.origin}/sse", "/sse", null, emptyMap(), null, it)
    }

    private fun upload(f: Fixture): StreamRecorder = StreamRecorder().also {
        val props = RelayFileRequestProperties(
            "${f.origin}/upload", "/upload", null, linkedMapOf("Content-Length" to "4"), null,
            RelayStreamCallback { out -> out.write(byteArrayOf(1, 2, 3, 4)) },
        )
        f.executor.uploadFile(props, it, null)
    }

    private fun download(f: Fixture): StreamRecorder = StreamRecorder().also {
        val target = File.createTempFile("tls-download-", ".bin").apply { delete() }
        f.executor.downloadFile(RelayFileRequestProperties("${f.origin}/d", "/d", target.absolutePath, null, linkedMapOf(), null), it)
    }

    @Test
    fun `a refused handshake on the data path stops the origin and asks for no replacement pair`() {
        val f = Fixture()
        f.get()
        assertTrue(f.lifecycle.loopActive(origin))
        // The first lease refills the pool to its minimum in the background; let it land.
        assertTrue(eventually { f.freePairs() == 3 })
        val pairCalls = f.controlPlane.pairCalls.get()
        f.transport.failWith = handshakeRefused()

        val refused = assertFailsWith<RelayClientCertificateException> { f.get() }
        assertEquals("handshake_refused", refused.reason)
        assertTrue(f.lifecycle.isStopped(origin))
        assertFalse(f.lifecycle.loopActive(origin), "the keep-alive loop stopped")
        assertEquals(2, f.freePairs(), "the refused request's pair is discarded")
        assertFailsWith<RelayClientCertificateException> { f.get() }
        Thread.sleep(200)
        assertEquals(1, f.freePairs(), "below the minimum and still no refill")
        assertEquals(pairCalls, f.controlPlane.pairCalls.get(), "no refill or replacement while stopped")

        f.transport.failWith = null
        assertEquals(200, f.get().statusCode)
        assertFalse(f.lifecycle.isStopped(origin), "a relay answer clears the stop")
        assertTrue(f.lifecycle.loopActive(origin), "and restarts the loop")
    }

    @Test
    fun `an untrusted server stops the origin too, an unavailable identity does not`() {
        val f = Fixture()
        f.get()
        f.transport.failWith = untrusted()
        assertFailsWith<RelayServerCertificateUntrustedException> { f.get() }
        assertTrue(f.lifecycle.isStopped(origin))

        val g = Fixture()
        g.get()
        g.transport.failWith = RelayTlsFailure(RelayClientIdentityUnavailableException("gone", IOException("ks")))
        assertFailsWith<RelayClientIdentityUnavailableException> { g.get() }
        assertFalse(g.lifecycle.isStopped(origin))
        assertTrue(g.lifecycle.loopActive(origin))
    }

    @Test
    fun `a keep-alive refused at the handshake or with 484 stops the loop and the next tick is never sent`() {
        for (failure in listOf(handshakeRefused(), controlPlane484("authz_revoked"))) {
            val f = Fixture()
            f.get()
            f.controlPlane.failKeepAliveWith = failure
            f.scheduler.tick()
            assertTrue(f.lifecycle.isStopped(origin), failure.toString())
            assertFalse(f.lifecycle.loopActive(origin))
            assertEquals(1, f.controlPlane.keepAliveCalls.get())
        }
    }

    @Test
    fun `a control plane 484 reaches send as the typed exception, SSE and uploads as 484 with the header`() {
        val f = Fixture()
        f.controlPlane.failWith = controlPlane484("client_cert_required")

        val refused = assertFailsWith<RelayClientCertificateException> { f.get() }
        assertEquals("client_cert_required", refused.reason)
        assertEquals(484, refused.statusCode)
        assertEquals("the relay said no", refused.serverMessage)
        assertEquals("client_cert_required: the relay said no", refused.message)
        assertIs<RelayControlPlaneException>(refused.cause)
        assertTrue(f.lifecycle.isStopped(origin))
        assertEquals(0, f.transport.calls.get(), "no pair, no frame")

        val (status, message, headers) = sse(f).error.get()
        assertEquals(484, status)
        assertEquals("client_cert_required: the relay said no", message)
        assertEquals(listOf("484 client_cert_required"), headers!![RelayError.HEADER])

        val uploaded = upload(f).response.get()
        assertEquals(484, uploaded.first)
        assertEquals("client_cert_required: the relay said no", uploaded.second)
    }

    @Test
    fun `a data path 484 keeps the HTTP status, reads the ERROR frame's message and stops the origin`() {
        val f = Fixture()
        f.get()
        f.transport.refusal = "client_cert_forbidden" to "not in this host's allowed list"
        assertEquals(484, f.get().statusCode, "send keeps onError(response)")
        assertTrue(f.lifecycle.isStopped(origin))

        val (status, message, headers) = sse(f).error.get()
        assertEquals(484, status)
        assertEquals("client_cert_forbidden: not in this host's allowed list", message)
        assertEquals("484 client_cert_forbidden", headers!![RelayError.HEADER]!!.single())

        val uploaded = upload(f).response.get()
        assertEquals(484, uploaded.first)
        assertEquals("client_cert_forbidden: not in this host's allowed list", uploaded.second)
    }

    @Test
    fun `the kinds with no reply reach onFailure on SSE, upload and download`() {
        for (failure in listOf(handshakeRefused(), untrusted(), RelayTlsFailure(RelayClientIdentityUnavailableException("gone", null)))) {
            val f = Fixture()
            f.get()
            f.transport.failWith = failure
            assertEquals(failure.publicException, sse(f).failure.get(), "SSE")
            f.transport.failWith = failure
            val up = upload(f)
            assertEquals(failure.publicException, up.failure.get(), "upload")
            assertNull(up.response.get())
            assertEquals(failure.publicException, download(f).failure.get(), "download")
        }
    }

    @Test
    fun `a new identity repairs every origin before its next call, with no token presented`() {
        var key: String? = "aaaa"
        val f = Fixture(identityKey = { key })
        f.get()
        assertEquals(1, f.controlPlane.authenticateCalls.get())

        f.lifecycle.markIdentityChanged("aaaa")
        f.get()
        assertEquals(1, f.controlPlane.authenticateCalls.get(), "the same identity needs no repair")

        key = "bbbb"
        f.lifecycle.markIdentityChanged("bbbb")
        f.get()
        assertEquals(2, f.controlPlane.authenticateCalls.get())
        assertNull(f.controlPlane.presentedTokens.last(), "the token bound to the old identity is dropped")

        key = "cccc"
        f.lifecycle.markIdentityChanged("cccc")
        val keepAlives = f.controlPlane.keepAliveCalls.get()
        f.scheduler.tick()
        assertEquals(keepAlives, f.controlPlane.keepAliveCalls.get(), "the tick repairs instead of sending a keep-alive")
        assertEquals(3, f.controlPlane.authenticateCalls.get())
    }

    @Test
    fun `a pass-through answer clears the stop, and a pass-through 484 refusal sets it`() {
        val f = Fixture()
        f.controlPlane.discovery = com.eclypses.relay.session.testDiscovery(""","passThroughRoutes":["/health"]""")
        val health = { f.executor.executeBuffered("${f.origin}/health", "/health", null, "GET", ByteArray(0), emptyMap(), null) }
        assertEquals(200, health().statusCode)
        f.lifecycle.noteStopKind(origin)
        assertEquals(200, health().statusCode)
        assertFalse(f.lifecycle.isStopped(origin))
        f.transport.refusal = "client_cert_required" to ""
        assertEquals(484, health().statusCode)
        assertTrue(f.lifecycle.isStopped(origin))
    }

    @Test
    fun `a new identity also clears the stopped state`() {
        val f = Fixture()
        f.get()
        f.lifecycle.noteStopKind(origin)
        assertTrue(f.lifecycle.isStopped(origin))
        f.lifecycle.markIdentityChanged(null)
        assertFalse(f.lifecycle.isStopped(origin))
        assertEquals(200, f.get().statusCode)
        assertTrue(f.lifecycle.loopActive(origin))
    }

    @Test
    fun `R2 a call whose token refresh is refused at the handshake makes one refused attempt and stops`() {
        val f = Fixture()
        f.agingTokens()
        f.warm()
        f.controlPlane.failWith = handshakeRefused()
        f.transport.failWith = handshakeRefused()
        val before = f.attempts()
        assertEquals("handshake_refused", assertFailsWith<RelayClientCertificateException> { f.get() }.reason)
        assertEquals(1, f.attempts() - before, "the refresh's auth, and no frame after it")
        assertTrue(f.lifecycle.isStopped(origin))
        assertFalse(f.lifecycle.loopActive(origin))
    }

    @Test
    fun `R2 a keep-alive tick whose token refresh is refused sends no keep-alive`() {
        val f = Fixture()
        f.agingTokens()
        f.warm()
        f.controlPlane.failWith = handshakeRefused()
        val before = f.attempts()
        val keepAlives = f.controlPlane.keepAliveCalls.get()
        f.scheduler.tick()
        assertEquals(1, f.attempts() - before)
        assertEquals(keepAlives, f.controlPlane.keepAliveCalls.get())
        assertTrue(f.lifecycle.isStopped(origin))
        assertFalse(f.lifecycle.loopActive(origin))
    }

    @Test
    fun `R2 a repair whose drop list is refused does not authenticate into a second refusal`() {
        val f = Fixture()
        f.warm()
        f.controlPlane.failWith = handshakeRefused()
        val before = f.attempts()
        val auths = f.controlPlane.authenticateCalls.get()
        assertFailsWith<RelayTlsFailure> { f.lifecycle.manualRepair(origin) }
        assertEquals(1, f.attempts() - before, "the drop list keep-alive only")
        assertEquals(auths, f.controlPlane.authenticateCalls.get())
        assertTrue(f.lifecycle.isStopped(origin))
    }

    @Test
    fun `R2 a stale pool whose drop list is refused is not renewed into a second refusal`() {
        var now = 1_000_000L
        val f = Fixture(clockMillis = { now })
        f.controlPlane.discovery = com.eclypses.relay.session.testDiscovery(""","sessionTimeoutSeconds":7200""")
        f.warm()
        now += 7_201_000
        f.controlPlane.failWith = handshakeRefused()
        val before = f.attempts()
        f.scheduler.tick()
        assertEquals(1, f.attempts() - before, "the drop list keep-alive only")
        assertEquals(1, f.controlPlane.authenticateCalls.get())
        assertTrue(f.lifecycle.isStopped(origin))
    }

    @Test
    fun `R4 a stopped origin stays quiet through updateSettings and a tick already queued`() {
        val f = Fixture()
        f.get()
        f.lifecycle.noteStopKind(origin)
        f.lifecycle.updateSettings(
            origin,
            com.eclypses.relay.RelayClientSettings.Builder()
                .setMinPairs(2).setBasePairs(2).setMaxPairs(6).setKeepAliveIntervalSeconds(120).build(),
        )
        assertFalse(f.lifecycle.loopActive(origin), "updateSettings does not restart a stopped origin")
        val keepAlives = f.controlPlane.keepAliveCalls.get()
        f.scheduler.tick()
        assertEquals(keepAlives, f.controlPlane.keepAliveCalls.get(), "a tick queued before the stop sends nothing")
        f.lifecycle.noteRelayAnswered(origin)
        assertTrue(f.lifecycle.loopActive(origin))
    }

    @Test
    fun `R4 a stop and an answer racing leave the loop running exactly when the origin is not stopped`() {
        val f = Fixture()
        f.get()
        repeat(300) { round ->
            f.lifecycle.noteStopKind(origin)
            val barrier = java.util.concurrent.CyclicBarrier(2)
            val stop = Thread { barrier.await(); f.lifecycle.noteStopKind(origin) }
            val answer = Thread { barrier.await(); f.lifecycle.noteRelayAnswered(origin) }
            stop.start()
            answer.start()
            stop.join()
            answer.join()
            assertEquals(!f.lifecycle.isStopped(origin), f.lifecycle.loopActive(origin), "round $round")
        }
    }

    @Test
    fun `R8 an identity set while an auth is in flight is not taken for the token's, so the next call repairs`() {
        var key: String? = "aaaa"
        val f = Fixture(identityKey = { key })
        f.controlPlane.duringAuthenticate = { key = "bbbb" }
        f.get()
        f.controlPlane.duringAuthenticate = {}
        f.lifecycle.markIdentityChanged("bbbb")
        f.get()
        assertEquals(2, f.controlPlane.authenticateCalls.get(), "the token issued under aaaa is replaced, so no 475")
        assertNull(f.controlPlane.presentedTokens.last())
    }
}
