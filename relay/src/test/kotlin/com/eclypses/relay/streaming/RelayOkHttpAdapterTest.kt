package com.eclypses.relay.streaming

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import org.junit.jupiter.api.Test

/**
 * The adapter is where an OkHttp request is flattened into the shape the frame carries.
 * OkHttp keeps headers as a multimap and the frame's header section is a JSON object, so
 * the flattening is lossy unless it is done deliberately.
 */
class RelayOkHttpAdapterTest {

    @Test
    fun `repeated header values are all kept, one per line`() {
        val request = Request.Builder()
            .url("https://api.example.com/data")
            .addHeader("Accept", "text/plain")
            .addHeader("Accept", "application/json")
            .build()

        val headers = RelayOkHttpAdapter.headers(request)

        // Headers.get() returns only the last value, which would silently lose text/plain,
        // and a comma join is wrong for Cookie. Each value is kept for the frame's array.
        assertEquals("text/plain\napplication/json", headers["Accept"])
    }

    @Test
    fun `a single valued header is unchanged`() {
        val request = Request.Builder()
            .url("https://api.example.com/data")
            .addHeader("X-Tenant-Id", "acme")
            .build()

        assertEquals("acme", RelayOkHttpAdapter.headers(request)["X-Tenant-Id"])
    }

    /**
     * The usual way to build an OkHttp POST puts the media type on the body, not in the
     * headers; OkHttp's own BridgeInterceptor copies it into a header only at send time,
     * after the relay has already taken the request. Reading `request.headers` alone sent
     * the origin no Content-Type at all.
     */
    @Test
    fun `the body's media type travels as Content-Type`() {
        val request = Request.Builder()
            .url("https://api.example.com/login")
            .post("""{"u":"a"}""".toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        assertEquals("application/json; charset=utf-8", RelayOkHttpAdapter.headers(request)["Content-Type"])
    }

    @Test
    fun `an explicit Content-Type header wins over the body's media type`() {
        val request = Request.Builder()
            .url("https://api.example.com/login")
            .header("content-type", "application/vnd.acme+json")
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()

        val headers = RelayOkHttpAdapter.headers(request)

        // OkHttp sends the explicit header and ignores the body's type; so does the relay.
        assertEquals("application/vnd.acme+json", headers["content-type"])
        assertEquals(1, headers.keys.count { it.equals("Content-Type", ignoreCase = true) })
    }

    @Test
    fun `a body with no media type adds no Content-Type`() {
        val request = Request.Builder()
            .url("https://api.example.com/raw")
            .post(byteArrayOf(1, 2, 3).toRequestBody(null))
            .build()

        assertEquals(null, RelayOkHttpAdapter.headers(request)["Content-Type"])
    }

    @Test
    fun `route carries the query string when there is one`() {
        val withQuery = Request.Builder().url("https://api.example.com/a/b?x=1&y=2").build()
        val without = Request.Builder().url("https://api.example.com/a/b").build()

        assertEquals("/a/b?x=1&y=2", RelayOkHttpAdapter.route(withQuery))
        assertEquals("/a/b", RelayOkHttpAdapter.route(without))
    }

    @Test
    fun `a body several segments long is copied out whole`() {
        val payload = ByteArray(200_000) { (it % 251).toByte() } // several Okio segments
        val request = Request.Builder()
            .url("https://api.example.com/upload")
            .post(payload.toRequestBody("application/octet-stream".toMediaType()))
            .build()

        assertContentEquals(payload, RelayOkHttpAdapter.body(request))
    }

    @Test
    fun `a body of unknown length still arrives`() {
        val payload = "streamed".toByteArray()
        val body = object : okhttp3.RequestBody() {
            override fun contentType() = null
            override fun contentLength() = -1L
            override fun writeTo(sink: okio.BufferedSink) { sink.write(payload) }
        }
        val request = Request.Builder().url("https://api.example.com/x").post(body).build()

        assertContentEquals(payload, RelayOkHttpAdapter.body(request))
    }

    @Test
    fun `the body buffer holds the whole body`() {
        val payload = ByteArray(200_000) { (it % 251).toByte() }
        val request = Request.Builder()
            .url("https://api.example.com/upload")
            .post(payload.toRequestBody("application/octet-stream".toMediaType()))
            .build()

        assertContentEquals(payload, RelayOkHttpAdapter.bodyBuffer(request).readByteArray())
    }
}
