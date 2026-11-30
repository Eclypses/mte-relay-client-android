package com.eclypses.relay.tls

import java.io.IOException
import okhttp3.Interceptor
import okhttp3.Response

/**
 * A network interceptor that sends nothing on a connection whose handshake left out the identity because
 * the server named no key type it fits, and closes that connection so no later call reuses it.
 */
internal class KeyTypeGuard(private val factory: RecordingSocketFactory) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val socket = chain.connection()?.socket()
        if (socket != null && factory.recordOf(socket)?.keyTypeRefused == true) {
            runCatching { socket.close() }
            throw KeyTypeRefusedIOException()
        }
        return chain.proceed(chain.request())
    }
}

/** Raised by [KeyTypeGuard]; the classifier reports it as `handshake_refused` with the key type note. */
internal class KeyTypeRefusedIOException : IOException(
    "the server asked for a client certificate with no key type this identity can sign with; nothing was sent",
)
