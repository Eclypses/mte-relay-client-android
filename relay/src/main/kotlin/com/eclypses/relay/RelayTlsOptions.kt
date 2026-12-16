package com.eclypses.relay

import com.eclypses.relay.tls.TlsTrust
import java.security.cert.X509Certificate
import java.util.Collections

/**
 * TLS settings for every connection the relay opens: the client identity to present and the
 * certificate authorities to trust. Pass to `Relay.getInstance(context, httpClient, cookiesEnabled, tlsOptions)`.
 */
class RelayTlsOptions private constructor(
    /** The identity to present, or null to present none until `Relay.setClientIdentity`. */
    val clientIdentity: RelayClientIdentity?,
    /** The only anchors trusted for the relay's hosts, or null for the platform's trust. */
    val trustedCertificates: List<X509Certificate>?,
) {

    override fun equals(other: Any?): Boolean =
        other is RelayTlsOptions &&
            clientIdentity == other.clientIdentity &&
            TlsTrust.sameAnchors(trustedCertificates, other.trustedCertificates)

    override fun hashCode(): Int = 31 * (clientIdentity?.hashCode() ?: 0) + TlsTrust.derSet(trustedCertificates).hashCode()

    override fun toString(): String =
        "RelayTlsOptions(clientIdentity=$clientIdentity, trustedCertificates=${trustedCertificates?.size ?: "platform"})"

    class Builder {
        private var clientIdentity: RelayClientIdentity? = null
        private var trustedCertificates: List<X509Certificate>? = null

        fun clientIdentity(identity: RelayClientIdentity?): Builder = apply { clientIdentity = identity }

        /** An empty list means the same as null: the platform's trust. */
        fun trustedCertificates(certificates: List<X509Certificate>?): Builder = apply {
            trustedCertificates = certificates?.takeIf { it.isNotEmpty() }?.let { Collections.unmodifiableList(ArrayList(it)) }
        }

        fun build(): RelayTlsOptions = RelayTlsOptions(clientIdentity, trustedCertificates)
    }
}
