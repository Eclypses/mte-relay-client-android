package com.eclypses.relay.tls

/** What one TLS socket saw of the server's certificate request, read when its call fails. */
internal class HandshakeRecord(
    val host: String?,
    val port: Int,
    val createdAtNanos: Long,
    val hasIdentity: Boolean,
) {
    @Volatile
    var certificateRequested: Boolean = false
        private set

    @Volatile
    var certificateRequestedAtNanos: Long = 0L
        private set

    @Volatile
    var aliasReturned: Boolean = false

    /** The server asked for a certificate and no key type it named fits the identity. */
    val keyTypeRefused: Boolean
        get() = certificateRequested && hasIdentity && !aliasReturned

    /** Keeps the first request's time; a provider may ask once per key type. */
    fun noteCertificateRequest(nowNanos: Long) {
        if (certificateRequested) return
        certificateRequestedAtNanos = nowNanos
        certificateRequested = true
    }
}
