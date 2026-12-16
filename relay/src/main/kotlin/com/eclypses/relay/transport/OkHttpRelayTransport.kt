package com.eclypses.relay.transport

import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import java.io.InputStream

/**
 * Native OkHttp transport adapter for V5 binary relay payload execution.
 */
class OkHttpRelayTransport internal constructor(
    private val http: RelayHttp,
) : RelayTransport {

    constructor(httpClient: OkHttpClient) : this(RelayHttp.of(httpClient))

    // internal rather than private so the module's tests can assert that this client and the
    // control-plane client share one cookie store, which is what keeps a load balancer's
    // affinity cookie consistent across auth, pair, keepalive and frame POSTs.
    internal val httpClient: OkHttpClient
        get() = http.client

    override fun execute(request: RelayTransportRequest): RelayTransportResponse {
        val targetUrl = request.origin.trimEnd('/') + "/" + request.route.trimStart('/')
        val httpRequestBuilder = Request.Builder()
            .url(targetUrl)
            .post(SlicedByteArrayBody(request.payload, request.payloadLength))

        RelayHeaderValues.addTo(httpRequestBuilder, request.headers)

        send(httpRequestBuilder.build(), request.cancelSignal).use { response ->
            val payload = response.body?.bytes() ?: ByteArray(0)
            val headers = RelayHeaderValues.of(response.headers)
            return RelayTransportResponse(
                statusCode = response.code,
                payload = payload,
                headers = headers,
            )
        }
    }

    override fun executeDownloadStreaming(
        request: RelayTransportRequest,
        responseBodyHandler: (statusCode: Int, headers: Map<String, String>, bodyStream: InputStream) -> RelayTransportResponse,
    ): RelayTransportResponse {
        val targetUrl = request.origin.trimEnd('/') + "/" + request.route.trimStart('/')
        val httpRequestBuilder = Request.Builder()
            .url(targetUrl)
            .post(SlicedByteArrayBody(request.payload, request.payloadLength))
        RelayHeaderValues.addTo(httpRequestBuilder, request.headers)
        send(httpRequestBuilder.build(), request.cancelSignal).use { response ->
            val headers = RelayHeaderValues.of(response.headers)
            val body = response.body
                ?: return RelayTransportResponse(response.code, ByteArray(0), headers)
            // Keep the connection open and pass the live stream to the handler
            return responseBodyHandler(response.code, headers, body.byteStream())
        }
    }

    override fun executeStreaming(request: RelayStreamingTransportRequest): RelayTransportResponse {
        val targetUrl = request.origin.trimEnd('/') + "/" + request.route.trimStart('/')
        val body = object : RequestBody() {
            override fun contentType(): MediaType = BINARY_MEDIA_TYPE
            override fun contentLength(): Long = request.contentLength

            // The writer cannot replay the stream, so OkHttp must not retry it on a new connection.
            override fun isOneShot(): Boolean = true

            override fun writeTo(sink: BufferedSink) {
                sink.outputStream().use { out -> request.bodyWriter(out) }
            }
        }
        val httpRequestBuilder = Request.Builder()
            .url(targetUrl)
            .post(body)
        RelayHeaderValues.addTo(httpRequestBuilder, request.headers)
        send(httpRequestBuilder.build(), request.cancelSignal).use { response ->
            val payload = response.body?.bytes() ?: ByteArray(0)
            val headers = RelayHeaderValues.of(response.headers)
            return RelayTransportResponse(
                statusCode = response.code,
                payload = payload,
                headers = headers,
            )
        }
    }

    override fun executePassThrough(request: RelayPassThroughRequest): RelayTransportResponse {
        val builder = Request.Builder().url(request.url)
        RelayHeaderValues.addTo(builder, request.headers)

        // The caller's own Content-Type belongs on this request: nothing is framed, so there
        // is no octet-stream envelope to describe. A verb that does not take a body keeps a
        // null one, so a GET stays a valid GET rather than carrying a zero-length body.
        val body = when {
            request.body != null -> {
                val contentType = request.headers.entries
                    .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
                    ?.value
                    ?.let(RelayHeaderValues::first)
                    ?.toMediaTypeOrNull()
                request.body.toRequestBody(contentType)
            }
            request.method.uppercase() in METHODS_REQUIRING_BODY ->
                ByteArray(0).toRequestBody(null)
            else -> null
        }
        builder.method(request.method, body)

        send(builder.build(), request.cancelSignal).use { response ->
            val headers = RelayHeaderValues.of(response.headers)
            return RelayTransportResponse(
                statusCode = response.code,
                payload = response.body?.bytes() ?: ByteArray(0),
                headers = headers,
            )
        }
    }

    private fun send(request: Request, cancelSignal: RelayCancelSignal?): Response =
        http.execute(request) { call -> cancelSignal?.onCancel(call::cancel) }

    companion object {
        private val BINARY_MEDIA_TYPE = "application/octet-stream".toMediaType()

        /**
         * Verbs OkHttp requires a request body for. Spelled out rather than taken from
         * `okhttp3.internal.http.HttpMethod`, which is internal API and free to move.
         */
        private val METHODS_REQUIRING_BODY = setOf("POST", "PUT", "PATCH", "PROPPATCH", "REPORT")
    }
}

/**
 * The frame as a request body, written a slice at a time.
 *
 * OkHttp's byte-array body hands the whole array to one `sink.write`, and Okio copies all of
 * it into segments before any reaches the socket -- a second full copy of the frame. Near the
 * relay's cap that was the allocation that ran out of heap. Writing in slices keeps Okio to one
 * slice's worth, and the socket write paces the upload.
 */
internal class SlicedByteArrayBody(
    private val bytes: ByteArray,
    private val length: Int,
) : RequestBody() {
    override fun contentType(): MediaType = BINARY_MEDIA_TYPE
    override fun contentLength(): Long = length.toLong()

    override fun writeTo(sink: BufferedSink) {
        var offset = 0
        while (offset < length) {
            val count = minOf(SLICE_BYTES, length - offset)
            sink.write(bytes, offset, count)
            sink.emit()
            offset += count
        }
    }

    private companion object {
        const val SLICE_BYTES = 64 * 1024
        val BINARY_MEDIA_TYPE = "application/octet-stream".toMediaType()
    }
}
