package com.eclypses.relay.streaming

import okio.Buffer
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class RelayRequestBodyTest {

    private val payload = ByteArray(10_000) { (it % 241).toByte() }

    @Test
    fun `an array body reads in pieces, then the rest`() {
        val body = RelayRequestBody.of(payload)
        assertEquals(10_000L, body.size)
        val first = body.read(4_000)
        assertContentEquals(payload.copyOfRange(0, 4_000), first)
        assertContentEquals(payload.copyOfRange(4_000, 10_000), body.readRest())
    }

    @Test
    fun `a buffer body drains as it is read`() {
        val buffer = Buffer().write(payload)
        val body = RelayRequestBody.of(buffer)
        assertEquals(10_000L, body.size, "the size is fixed when the body is made")
        assertContentEquals(payload.copyOfRange(0, 4_000), body.read(4_000))
        assertEquals(6_000L, buffer.size, "read bytes leave the buffer")
        assertContentEquals(payload.copyOfRange(4_000, 10_000), body.readRest())
        assertEquals(0L, buffer.size)
    }

    @Test
    fun `an empty body is empty`() {
        assertTrue(RelayRequestBody.of(ByteArray(0)).isEmpty())
        assertTrue(RelayRequestBody.of(Buffer()).isEmpty())
    }
}
