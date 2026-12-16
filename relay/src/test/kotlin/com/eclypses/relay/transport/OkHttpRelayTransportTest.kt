package com.eclypses.relay.transport

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import org.junit.jupiter.api.Test

class OkHttpRelayTransportTest {

    @Test
    fun `execute sends binary post and maps response`() {
        var capturedUrl = ""
        var capturedMethod = ""
        var capturedContentType = ""
        var capturedHeader = ""
        var capturedBody = ByteArray(0)

        val client = OkHttpClient.Builder()
            .addInterceptor(
                Interceptor { chain ->
                    val request = chain.request()
                    capturedUrl = request.url.toString()
                    capturedMethod = request.method
                    capturedContentType = request.body?.contentType()?.toString() ?: ""
                    capturedHeader = request.header("x-relay") ?: ""
                    val buffer = Buffer()
                    request.body?.writeTo(buffer)
                    capturedBody = buffer.readByteArray()

                    Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(206)
                        .message("partial")
                        .addHeader("x-result", "ok")
                        .body("relay-response".toByteArray().toResponseBody())
                        .build()
                },
            )
            .build()

        val transport = OkHttpRelayTransport(client)
        val requestPayload = "relay-request".toByteArray()
        val response = transport.execute(
            RelayTransportRequest(
                origin = "https://relay.example/",
                route = "/",
                payload = requestPayload,
                headers = mapOf("x-relay" to "relay"),
            ),
        )

        assertEquals("https://relay.example/", capturedUrl)
        assertEquals("POST", capturedMethod)
        assertEquals("application/octet-stream", capturedContentType)
        assertEquals("relay", capturedHeader)
        assertContentEquals(requestPayload, capturedBody)

        assertEquals(206, response.statusCode)
        assertEquals("ok", response.headers["x-result"])
        assertContentEquals("relay-response".toByteArray(), response.payload)
    }

    @Test
    fun `executeStreaming sends streaming post with exact contentLength and invokes bodyWriter`() {
        var capturedContentLength = -1L
        var capturedContentType = ""
        var capturedHeader = ""
        var capturedBody = ByteArray(0)

        val expectedBody = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06)

        val client = OkHttpClient.Builder()
            .addInterceptor(
                Interceptor { chain ->
                    val request = chain.request()
                    capturedContentLength = request.body?.contentLength() ?: -1L
                    capturedContentType = request.body?.contentType()?.toString() ?: ""
                    capturedHeader = request.header("x-relay") ?: ""
                    val buffer = Buffer()
                    request.body?.writeTo(buffer)
                    capturedBody = buffer.readByteArray()

                    Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(201)
                        .message("created")
                        .addHeader("x-relay-result", "streaming-ok")
                        .body("streamed-response".toByteArray().toResponseBody())
                        .build()
                },
            )
            .build()

        val transport = OkHttpRelayTransport(client)
        val response = transport.executeStreaming(
            RelayStreamingTransportRequest(
                origin = "https://relay.example/",
                route = "/",
                contentLength = expectedBody.size.toLong(),
                headers = mapOf("x-relay" to "relay-stream"),
                bodyWriter = { out -> out.write(expectedBody) },
            ),
        )

        assertEquals(expectedBody.size.toLong(), capturedContentLength)
        assertEquals("application/octet-stream", capturedContentType)
        assertEquals("relay-stream", capturedHeader)
        assertContentEquals(expectedBody, capturedBody)

        assertEquals(201, response.statusCode)
        assertEquals("streaming-ok", response.headers["x-relay-result"])
        assertContentEquals("streamed-response".toByteArray(), response.payload)
    }

    @Test
    fun `only payloadLength bytes of the payload are sent`() {
        var captured = ByteArray(0)
        val client = OkHttpClient.Builder()
            .addInterceptor(
                Interceptor { chain ->
                    val buffer = Buffer()
                    chain.request().body?.writeTo(buffer)
                    captured = buffer.readByteArray()
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("ok")
                        .body(ByteArray(0).toResponseBody())
                        .build()
                },
            )
            .build()

        // A frame buffer larger than the frame in it, as the executor hands over.
        val buffer = "frame".toByteArray() + ByteArray(1024)
        OkHttpRelayTransport(client).execute(
            RelayTransportRequest(origin = "https://relay.example/", route = "/", payload = buffer, payloadLength = 5),
        )

        assertContentEquals("frame".toByteArray(), captured)
    }

    @Test
    fun `a frame several slices long is written whole and in order`() {
        val frame = ByteArray(200_000) { (it % 253).toByte() }
        val sink = Buffer()
        SlicedByteArrayBody(frame + ByteArray(99), frame.size).writeTo(sink)

        assertEquals(frame.size.toLong(), SlicedByteArrayBody(frame, frame.size).contentLength())
        assertContentEquals(frame, sink.readByteArray())
    }

    @Test
    fun `a cancel signal aborts a request blocked on a server that never answers`() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { silentServer ->
            val signal = RelayCancelSignal()
            val transport = OkHttpRelayTransport(OkHttpClient())
            val outcome = CompletableFuture.supplyAsync {
                runCatching {
                    transport.executeDownloadStreaming(
                        RelayTransportRequest(
                            origin = "http://127.0.0.1:${silentServer.localPort}",
                            route = "/proxy",
                            payload = ByteArray(1),
                            cancelSignal = signal,
                        ),
                    ) { _, _, _ -> throw AssertionError("nothing was sent back") }
                }.exceptionOrNull()
            }

            silentServer.accept().use {
                signal.cancel()
                assertIs<IOException>(outcome.get(5, TimeUnit.SECONDS))
            }
        }
    }

    @Test
    fun `a cancel that lands before the call exists still ends it`() {
        val signal = RelayCancelSignal().apply { cancel() }
        val transport = OkHttpRelayTransport(OkHttpClient())

        assertFailsWith<IOException> {
            transport.execute(
                RelayTransportRequest(
                    origin = "http://127.0.0.1:9",
                    route = "/proxy",
                    payload = ByteArray(1),
                    cancelSignal = signal,
                ),
            )
        }
    }
}
