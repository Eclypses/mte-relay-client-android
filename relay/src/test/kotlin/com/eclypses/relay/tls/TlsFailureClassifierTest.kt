package com.eclypses.relay.tls

import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLProtocolException
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import okhttp3.internal.http2.ConnectionShutdownException
import org.junit.jupiter.api.Test

class TlsFailureClassifierTest {
    private val now = 50_000_000_000L

    private fun requested(atNanos: Long = now - 1_000_000L, hasIdentity: Boolean = true, aliasReturned: Boolean = true) =
        HandshakeRecord("relay.example", 443, atNanos - 1, hasIdentity).apply {
            noteCertificateRequest(atNanos)
            this.aliasReturned = aliasReturned
        }

    private fun classify(failure: Throwable, record: HandshakeRecord?, canceled: Boolean = false, requireAlert: Boolean = false) =
        TlsFailureClassifier.classify(failure, record, canceled, now, requireAlert)

    @Test
    fun `a refusal after a certificate request is handshake_refused, whatever the exception says`() {
        val shapes = listOf(
            ConnectionShutdownException(),
            SocketException("Socket closed"),
            SSLProtocolException("Read error: TLSV1_ALERT_CERTIFICATE_REQUIRED"),
            SSLHandshakeException("Received fatal alert: certificate_required"),
        )
        for (failure in shapes) {
            assertIs<TlsFailureKind.HandshakeRefused>(classify(failure, requested()), failure.toString())
        }
    }

    @Test
    fun `no record, or a record without a certificate request, is never a refusal`() {
        assertNull(classify(ConnectionShutdownException(), null))
        val notRequested = HandshakeRecord("relay.example", 443, now, hasIdentity = true)
        assertNull(classify(ConnectionShutdownException(), notRequested))
    }

    @Test
    fun `a failure more than ten seconds after the certificate request is a network error`() {
        val old = requested(atNanos = now - TlsFailureClassifier.REFUSAL_WINDOW_NANOS - 1)
        assertNull(classify(SocketException("Broken pipe"), old))
        val edge = requested(atNanos = now - TlsFailureClassifier.REFUSAL_WINDOW_NANOS)
        assertIs<TlsFailureKind.HandshakeRefused>(classify(SocketException("Broken pipe"), edge))
    }

    @Test
    fun `timeouts and cancels are never refusals`() {
        assertNull(classify(SocketTimeoutException("timeout"), requested()))
        assertNull(classify(IOException("wrapped", SocketTimeoutException("read timed out")), requested()))
        assertNull(classify(IOException("Canceled"), requested(), canceled = true))
    }

    @Test
    fun `an untrusted server chain is serverCertificateUntrusted`() {
        val failure = SSLHandshakeException("PKIX path building failed").apply {
            initCause(CertificateException("unable to find valid certification path"))
        }
        val kind = classify(failure, requested())
        assertIs<TlsFailureKind.ServerUntrusted>(kind)
        assertEquals(failure, kind.cause)
    }

    @Test
    fun `a host name mismatch stays a network error`() {
        assertNull(classify(SSLPeerUnverifiedException("Hostname relay.example not verified"), requested()))
    }

    @Test
    fun `an unavailable identity wins over everything, even a cancel`() {
        val unavailable = ClientIdentityUnavailableIOException("u1", null, "gone")
        assertIs<TlsFailureKind.IdentityUnavailable>(classify(IOException("connect", unavailable), null, canceled = true))
        assertEquals("The client identity u1 could not be loaded: gone.", unavailable.message)
    }

    @Test
    fun `the WebSocket rule also needs an alert named in the chain`() {
        assertNull(classify(SocketException("Connection reset"), requested(), requireAlert = true))
        assertIs<TlsFailureKind.HandshakeRefused>(
            classify(SSLProtocolException("error:10000412:SSL routines:OPENSSL_internal:SSLV3_ALERT_BAD_CERTIFICATE"), requested(), requireAlert = true),
        )
        assertIs<TlsFailureKind.HandshakeRefused>(
            classify(IOException("upgrade", SSLHandshakeException("Received fatal alert: bad_certificate")), requested(), requireAlert = true),
        )
    }

    @Test
    fun `keyTypeRefused is set when the server asked and no offered key type fit the identity`() {
        val refused = classify(ConnectionShutdownException(), requested(aliasReturned = false))
        assertTrue((refused as TlsFailureKind.HandshakeRefused).keyTypeRefused)
        val noIdentity = classify(ConnectionShutdownException(), requested(hasIdentity = false, aliasReturned = false))
        assertTrue(!(noIdentity as TlsFailureKind.HandshakeRefused).keyTypeRefused)
    }

    @Test
    fun `the first certificate request time is kept`() {
        val record = HandshakeRecord("h", 1, 0, hasIdentity = true)
        record.noteCertificateRequest(5)
        record.noteCertificateRequest(9)
        assertEquals(5, record.certificateRequestedAtNanos)
    }
}
