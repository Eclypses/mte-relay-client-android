package com.eclypses.relay.streaming

import java.nio.charset.StandardCharsets
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import com.eclypses.relay.transport.RelayHeaderValues
import okio.Buffer

/**
 * Translates between OkHttp's request/response model and the relay streaming core, so wrapper-mode
 * calls ([com.eclypses.relay.Relay.send]) and interceptor-mode calls
 * ([com.eclypses.relay.interceptor.RelayMteInterceptor]) map an `okhttp3.Request` onto the relay frame
 * exactly the same way.
 */
object RelayOkHttpAdapter {

    /**
     * Sends [request] through the relay and folds the streamed response into one buffered
     * `okhttp3.Response`. Blocks until the response completes.
     */
    @JvmStatic
    @JvmOverloads
    fun execute(
        executor: RelayStreamingExecutor,
        request: Request,
        unencryptedHeaders: Array<String>?,
        pathnamePrefix: String?,
        operationId: String = executor.beginOperation(),
    ): Response {
        val relayResponse = executor.executeBufferedBody(
            serverPath = request.url.toString(),
            route = route(request),
            pathnamePrefix = pathnamePrefix,
            method = request.method,
            body = RelayRequestBody.of(bodyBuffer(request)),
            headers = headers(request),
            unencryptedHeaders = unencryptedHeaders,
            operationId = operationId,
        )
        return toOkHttpResponse(request, relayResponse)
    }

    /** The relay route: the request's path plus its query string, if any. */
    @JvmStatic
    fun route(request: Request): String {
        val query = request.url.encodedQuery
        return if (query.isNullOrBlank()) {
            request.url.encodedPath
        } else {
            request.url.encodedPath + "?" + query
        }
    }

    @JvmStatic
    fun headers(request: Request): Map<String, String> {
        val headers = linkedMapOf<String, String>()
        request.headers.names().forEach { name ->
            // OkHttp keeps repeated headers as separate values, and so does the frame: a
            // repeated header travels as an array (section 8.2) and the relay adds each one
            // upstream in order. A comma join is wrong for Cookie, whose separator is "; ".
            val values = request.headers.values(name)
            if (values.isNotEmpty()) {
                headers[name] = RelayHeaderValues.join(values)
            }
        }
        // OkHttp keeps a body's media type on the RequestBody, and its BridgeInterceptor copies
        // it into a Content-Type header only at send time -- after the relay has taken the
        // request. Without this, `post(json.toRequestBody(mediaType))`, the usual way to build
        // a POST, reached the origin with no Content-Type. An explicit header wins, as it
        // does in OkHttp.
        val mediaType = request.body?.contentType()
        if (mediaType != null && headers.keys.none { it.equals("Content-Type", ignoreCase = true) }) {
            headers["Content-Type"] = mediaType.toString()
        }
        return headers
    }

    @JvmStatic
    fun body(request: Request): ByteArray {
        val requestBody = request.body ?: return ByteArray(0)
        val buffer = Buffer()
        requestBody.writeTo(buffer)
        return buffer.readByteArray()
    }

    /**
     * The request body in an Okio [Buffer], for a framer that reads it once. Reading a Buffer
     * releases its segments as it goes, so the body shrinks while the frame grows; [body]
     * copies it out whole, which near the relay's cap held it twice beside the caller's copy.
     */
    @JvmStatic
    fun bodyBuffer(request: Request): Buffer {
        val buffer = Buffer()
        request.body?.writeTo(buffer)
        return buffer
    }

    /** Builds an error response carrying [errorMessage] for a request that never reached the relay. */
    @JvmStatic

    private fun toOkHttpResponse(request: Request, relayResponse: RelayBufferedBody): Response {
        val headersBuilder = okhttp3.Headers.Builder()
        // One line per value: a response with two Set-Cookie headers has two, as OkHttp
        // itself would give it, and its cookie jar reads them that way.
        RelayHeaderValues.addTo(headersBuilder, relayResponse.headers)
        val contentType = relayResponse.headers.entries
            .firstOrNull { it.key.equals(CONTENT_TYPE_HEADER, ignoreCase = true) }
            ?.value
            ?.let(RelayHeaderValues::first)
            ?.toMediaTypeOrNull()
            ?: DEFAULT_RESPONSE_MEDIA_TYPE.toMediaType()

        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(relayResponse.statusCode.coerceIn(MIN_STATUS_CODE, MAX_STATUS_CODE))
            .message("")
            .headers(headersBuilder.build())
            // The buffer becomes the body as it is: no copy of the payload is made here.
            .body(relayResponse.payload.asResponseBody(contentType, relayResponse.payload.size))
            .build()
    }

    private const val CONTENT_TYPE_HEADER = "Content-Type"
    private const val DEFAULT_RESPONSE_MEDIA_TYPE = "application/octet-stream"
    private const val ERROR_MEDIA_TYPE = "application/json; charset=utf-8"
    private const val MIN_STATUS_CODE = 100
    private const val MAX_STATUS_CODE = 599
}
