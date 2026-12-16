package com.eclypses.relay.transport

import com.eclypses.mte.wire.RelayError
import com.eclypses.relay.RelayClientCertificateException
import com.eclypses.relay.RelayClientIdentity
import com.eclypses.relay.RelayClientIdentityUnavailableException
import com.eclypses.relay.RelayException
import com.eclypses.relay.RelayServerCertificateUntrustedException
import com.eclypses.relay.RelayTlsOptions
import com.eclypses.relay.session.RelayControlPlaneException
import com.eclypses.relay.tls.ClientIdentityUnavailableIOException
import com.eclypses.relay.tls.KeyTypeGuard
import com.eclypses.relay.tls.TlsCallScope
import com.eclypses.relay.tls.TlsFailureClassifier
import com.eclypses.relay.tls.TlsFailureKind
import com.eclypses.relay.tls.TlsGeneration
import com.eclypses.relay.tls.TlsTrust
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Response

/**
 * The relay's TLS options and the identity generation in force. Each generation derives the control
 * plane and streaming clients again with its own socket factory; they keep the app client's pool.
 */
internal class RelayTlsState(
    options: RelayTlsOptions,
    private val controlPlaneBase: OkHttpClient,
    private val streamingBase: OkHttpClient,
) {
    val trustedCertificates = options.trustedCertificates
    private val trustManager = TlsTrust.trustManagerFor(trustedCertificates, controlPlaneBase)
    private val current = AtomicReference(clientsFor(1, options.clientIdentity))

    class Clients(
        val generation: TlsGeneration,
        val identity: RelayClientIdentity?,
        val controlPlane: OkHttpClient,
        val streaming: OkHttpClient,
    )

    fun clients(): Clients = current.get()

    fun identity(): RelayClientIdentity? = current.get().identity

    fun sameTrust(options: RelayTlsOptions): Boolean = TlsTrust.sameAnchors(trustedCertificates, options.trustedCertificates)

    /** Starts a new generation unless [identity] equals the current one; true when it changed. */
    @Synchronized
    fun setIdentity(identity: RelayClientIdentity?): Boolean {
        val now = current.get()
        if (now.identity == identity) return false
        current.set(clientsFor(now.generation.number + 1, identity))
        return true
    }

    /** Loads the current identity so a call that cannot connect fails before it leases a pair. */
    fun resolveCurrent() {
        val identity = current.get().identity ?: return
        try {
            identity.resolve()
        } catch (failure: ClientIdentityUnavailableIOException) {
            throw RelayClientIdentityUnavailableException(failure.message, failure)
        }
    }

    /** Executes [call], made from [clients], and turns a TLS failure with no response into a [RelayTlsFailure]. */
    fun execute(call: Call, clients: Clients): Response {
        val scope = TlsCallScope.begin()
        try {
            return call.execute()
        } catch (failure: IOException) {
            val url = call.request().url
            val record = TlsCallScope.recordFor(scope, clients.generation.factory, url.host, url.port)
            val kind = TlsFailureClassifier.classify(failure, record, call.isCanceled(), System.nanoTime())
                ?: throw failure
            throw RelayTlsFailure(publicException(kind, failure, clients.identity != null))
        } finally {
            TlsCallScope.end(scope)
        }
    }

    private fun clientsFor(number: Long, identity: RelayClientIdentity?): Clients {
        val generation = TlsGeneration(number, identity?.source, trustManager)
        return Clients(
            generation = generation,
            identity = identity,
            controlPlane = controlPlaneBase.newBuilder().sslSocketFactory(generation.factory, trustManager)
                .addNetworkInterceptor(KeyTypeGuard(generation.factory)).build(),
            streaming = streamingBase.newBuilder().sslSocketFactory(generation.factory, trustManager)
                .addNetworkInterceptor(KeyTypeGuard(generation.factory)).build(),
        )
    }

    private fun publicException(kind: TlsFailureKind, failure: IOException, hasIdentity: Boolean): RelayException =
        when (kind) {
            is TlsFailureKind.IdentityUnavailable ->
                RelayClientIdentityUnavailableException(kind.cause.message, kind.cause)
            is TlsFailureKind.ServerUntrusted ->
                RelayServerCertificateUntrustedException(
                    "The server's certificate is not trusted by this client (server_certificate_untrusted): " +
                        (kind.cause.message ?: kind.cause.javaClass.simpleName),
                    kind.cause,
                )
            is TlsFailureKind.HandshakeRefused ->
                RelayClientCertificateException(
                    RelayClientCertificateException.HANDSHAKE_REFUSED,
                    -1,
                    "",
                    refusalMessage(hasIdentity, kind, failure),
                    failure,
                )
        }

    private fun refusalMessage(hasIdentity: Boolean, kind: TlsFailureKind.HandshakeRefused, failure: IOException): String =
        buildString {
            when {
                kind.notSent -> append(
                    "handshake_refused: the server asked for a client certificate, but no key type it accepts fits " +
                        "this client's identity, so the identity was not presented and the request was not sent.",
                )
                hasIdentity -> append(
                    "handshake_refused: the server asked for a client certificate and then ended the TLS handshake. " +
                        "It refused the identity this client presented: the certificate may be expired, revoked, " +
                        "issued by a CA the server does not trust, or not allowed on this server.",
                )
                else -> append(
                    "handshake_refused: the server asked for a client certificate and then ended the TLS handshake. " +
                        "No client identity is set; set one in RelayTlsOptions or with Relay.setClientIdentity.",
                )
            }
            if (kind.keyTypeRefused && !kind.notSent) append(" The server asked for a key type this identity cannot sign with.")
            append(" (").append(failure.javaClass.simpleName)
            failure.message?.let { append(": ").append(it) }
            append(')')
        }
}

/** Carries a classified TLS failure through the `catch (IOException)` paths to the public boundary. */
internal class RelayTlsFailure(val publicException: RelayException) :
    IOException(publicException.message, publicException)

/** Maps relay failures onto the three public TLS kinds and says which of them stop an origin. */
internal object RelayTlsErrors {
    private val CLIENT_CERT_REASONS = setOf(
        RelayClientCertificateException.CLIENT_CERT_REQUIRED,
        RelayClientCertificateException.CLIENT_CERT_FORBIDDEN,
        RelayClientCertificateException.AUTHZ_REVOKED,
    )

    fun isClientCertRefusal(error: RelayError?): Boolean =
        error != null && error.code == REFUSAL_STATUS && error.reason in CLIENT_CERT_REASONS

    /** The public exception for [failure]: unwraps [RelayTlsFailure] and converts control plane 484s. */
    fun toPublic(failure: Throwable): Throwable = when {
        failure is RelayTlsFailure -> failure.publicException
        failure is RelayControlPlaneException && isClientCertRefusal(failure.error) ->
            RelayClientCertificateException(
                failure.error.reason,
                REFUSAL_STATUS,
                failure.serverMessage,
                refusalText(failure.error.reason, failure.serverMessage),
                failure,
            )
        else -> failure
    }

    /** `clientCertificateRefused` and `serverCertificateUntrusted` stop an origin; an unavailable identity does not. */
    fun isStopKind(failure: Throwable): Boolean = when (failure) {
        is RelayTlsFailure -> isStopKind(failure.publicException)
        is RelayClientCertificateException, is RelayServerCertificateUntrustedException -> true
        is RelayControlPlaneException -> isClientCertRefusal(failure.error)
        else -> false
    }

    /** True for the kinds that arrive with no HTTP reply, which listeners receive through `onFailure`. */
    fun isNoReplyKind(failure: Throwable): Boolean =
        (failure is RelayClientCertificateException && failure.statusCode != REFUSAL_STATUS) ||
            failure is RelayClientIdentityUnavailableException ||
            failure is RelayServerCertificateUntrustedException

    fun refusalText(reason: String, serverMessage: String): String =
        if (serverMessage.isEmpty()) reason else "$reason: $serverMessage"

    const val REFUSAL_STATUS = 484
}
