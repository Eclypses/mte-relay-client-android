package com.eclypses.relay.tls

import java.io.InterruptedIOException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/** A failure that is one of the three TLS kinds; anything else stays the network error it was. */
internal sealed class TlsFailureKind {
    /** [notSent]: [KeyTypeGuard] stopped the call because the identity fit no key type the server named. */
    class HandshakeRefused(val keyTypeRefused: Boolean, val notSent: Boolean = false) : TlsFailureKind()
    class IdentityUnavailable(val cause: ClientIdentityUnavailableIOException) : TlsFailureKind()
    class ServerUntrusted(val cause: SSLHandshakeException) : TlsFailureKind()
}

/**
 * Classifies a call that failed with no HTTP response. A refusal needs evidence from the connection
 * the call opened: the server asked for a certificate within [REFUSAL_WINDOW_NANOS] of the failure.
 */
internal object TlsFailureClassifier {
    const val REFUSAL_WINDOW_NANOS: Long = 10_000_000_000L

    /** [requireAlert] adds the WebSocket upgrade rule: an alert must also be named in the cause chain. */
    fun classify(
        failure: Throwable,
        record: HandshakeRecord?,
        canceled: Boolean,
        nowNanos: Long,
        requireAlert: Boolean = false,
    ): TlsFailureKind? {
        val chain = causeChain(failure)
        chain.firstNotNullOfOrNull { it as? ClientIdentityUnavailableIOException }
            ?.let { return TlsFailureKind.IdentityUnavailable(it) }
        if (canceled) return null
        if (chain.any { it is KeyTypeRefusedIOException }) return TlsFailureKind.HandshakeRefused(keyTypeRefused = true, notSent = true)
        val handshake = chain.firstNotNullOfOrNull { it as? SSLHandshakeException }
        if (handshake != null && causeChain(handshake).any { it is CertificateException }) {
            return TlsFailureKind.ServerUntrusted(handshake)
        }
        if (chain.any { it is SSLPeerUnverifiedException || it is InterruptedIOException }) return null
        if (record == null || !record.certificateRequested) return null
        if (nowNanos - record.certificateRequestedAtNanos > REFUSAL_WINDOW_NANOS) return null
        if (requireAlert && chain.none { it is SSLException && it.message.orEmpty().let(::namesAlert) }) return null
        return TlsFailureKind.HandshakeRefused(record.keyTypeRefused)
    }

    private fun namesAlert(message: String): Boolean =
        message.contains("ALERT") || message.contains("Received fatal alert")

    private fun causeChain(failure: Throwable): List<Throwable> {
        val seen = ArrayList<Throwable>()
        var next: Throwable? = failure
        while (next != null && seen.none { it === next }) {
            seen += next
            next.suppressed.forEach { if (seen.none { s -> s === it }) seen += it }
            next = next.cause
        }
        return seen
    }
}
