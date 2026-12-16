package com.eclypses.relay.streaming

import okio.Buffer

/**
 * A request body the framer reads once, front to back.
 *
 * Over an Okio [Buffer] each read releases the segments it consumed, so the body shrinks as
 * the encrypted frame grows instead of both being held whole. Near the relay's cap that is the
 * difference between a send that fits in the heap and one that does not. A request that meets
 * a refusal is never resent, so nothing needs the body after it is framed.
 */
class RelayRequestBody private constructor(
    private val array: ByteArray?,
    private val buffer: Buffer?,
) {
    /** The body's length in bytes, as the relay counts it. */
    val size: Long = array?.size?.toLong() ?: buffer!!.size

    private var offset = 0

    fun isEmpty(): Boolean = size == 0L

    /** The next [count] bytes. */
    fun read(count: Int): ByteArray {
        array?.let { bytes ->
            return bytes.copyOfRange(offset, offset + count).also { offset += count }
        }
        return buffer!!.readByteArray(count.toLong())
    }

    /** Everything not yet read. */
    fun readRest(): ByteArray {
        array?.let { bytes ->
            return if (offset == 0) bytes else bytes.copyOfRange(offset, bytes.size)
        }
        return buffer!!.readByteArray()
    }

    companion object {
        @JvmStatic
        fun of(bytes: ByteArray): RelayRequestBody = RelayRequestBody(bytes, null)

        @JvmStatic
        fun of(buffer: Buffer): RelayRequestBody = RelayRequestBody(null, buffer)
    }
}
