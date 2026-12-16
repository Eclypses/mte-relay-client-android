package com.eclypses.relay.tls

import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import okhttp3.OkHttp
import org.junit.jupiter.api.Test

/** R3: under OkHttp 4 an empty call scope means a pooled connection, never another thread's handshake. */
class TlsCallScopeTest {
    private val loopback = InetAddress.getByName("127.0.0.1")

    @Test
    fun `an empty scope under OkHttp 4 ignores a record another thread made for the same endpoint`() {
        assertEquals("4.12.0", OkHttp.VERSION, "the bundled OkHttp")
        assertTrue(TlsCallScope.connectsOnCallThread)
        val factory = RecordingSocketFactory(null, TlsTrust.trustManagerFor(null, null))
        ServerSocket(0, 1, loopback).use { listener ->
            val port = listener.localPort
            val scope = TlsCallScope.begin()
            try {
                val other = Thread { factory.createSocket("127.0.0.1", port).close() }
                other.start()
                other.join()
                assertNotNull(factory.lastRecord("127.0.0.1", port, scope.startNanos), "the other thread's record")
                assertNull(scope.record)
                assertNull(TlsCallScope.recordFor(scope, factory, "127.0.0.1", port))
            } finally {
                TlsCallScope.end(scope)
            }
        }
    }

    @Test
    fun `a socket opened on the scope's thread is the scope's record and its socket's`() {
        val factory = RecordingSocketFactory(null, TlsTrust.trustManagerFor(null, null))
        ServerSocket(0, 1, loopback).use { listener ->
            val scope = TlsCallScope.begin()
            try {
                factory.createSocket("127.0.0.1", listener.localPort).use { socket ->
                    val record = assertNotNull(TlsCallScope.recordFor(scope, factory, "127.0.0.1", listener.localPort))
                    assertSame(record, factory.recordOf(socket))
                }
            } finally {
                TlsCallScope.end(scope)
            }
        }
    }
}
