package com.eclypses.relay.tls

import com.eclypses.mte.wire.RelayAction
import com.eclypses.mte.wire.RelayRegistry
import com.eclypses.relay.RelayClientCertificateException
import com.eclypses.relay.RelayClientIdentity
import com.eclypses.relay.RelayComponents
import com.eclypses.relay.RelayException
import com.eclypses.relay.RelayTlsOptions
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Test

/** P1 under SunJSSE, the PKCS#12 error texts, equality, the order rules and the registry rows. */
class ClientIdentityTest {

    private fun fixture(name: String): ByteArray =
        requireNotNull(javaClass.getResourceAsStream("/pkcs12/$name")) { "missing fixture $name" }.readBytes()

    @Test
    fun `P1 the 3des, legacy and OpenSSL 3 default forms all load under SunJSSE`() {
        for (name in listOf("3des.p12", "legacy.p12", "modern.p12")) {
            val source = Pkcs12Source.parse(fixture(name), "mte-test".toCharArray())
            val resolved = source.resolve()
            assertEquals("fixture", resolved.label, name)
            assertEquals("EC", resolved.privateKey.algorithm, name)
            assertEquals(64, source.key().length, name)
        }
        assertEquals(
            Pkcs12Source.parse(fixture("3des.p12"), "mte-test".toCharArray()),
            Pkcs12Source.parse(fixture("modern.p12"), "mte-test".toCharArray()),
            "one leaf in two containers is one identity",
        )
    }

    @Test
    fun `a wrong password gives the read failure text naming the export command`() {
        val failure = assertFailsWith<RelayException> {
            RelayClientIdentity.pkcs12(fixture("3des.p12"), "wrong".toCharArray())
        }
        val message = requireNotNull(failure.message)
        assertTrue(message.startsWith("Could not read the PKCS#12 data ("), message)
        assertTrue(message.contains("The password may be wrong"), message)
        assertTrue(message.endsWith("-certpbe PBE-SHA1-3DES -keypbe PBE-SHA1-3DES -macalg sha1 -in client.crt -inkey client.key -certfile ca.crt -out client.p12"), message)
        assertTrue(failure.cause is Pkcs12Exception)
    }

    @Test
    fun `garbage and a file without a key each say so`() {
        val garbage = assertFailsWith<RelayException> { RelayClientIdentity.pkcs12(byteArrayOf(1, 2, 3), CharArray(0)) }
        assertTrue(garbage.message!!.startsWith("Could not read the PKCS#12 data"))
        val noKey = assertFailsWith<RelayException> { RelayClientIdentity.pkcs12(fixture("cert-only.p12"), "mte-test".toCharArray()) }
        assertEquals(Pkcs12Source.NO_KEY, noKey.message)
    }

    @Test
    fun `the caller's password array is left as it was`() {
        val password = "mte-test".toCharArray()
        RelayClientIdentity.pkcs12(fixture("3des.p12"), password)
        assertEquals("mte-test", String(password))
    }

    @Test
    fun `identities compare by leaf and alias`() {
        assertEquals(TlsTestPki.identity(TlsTestPki.client), TlsTestPki.identity(TlsTestPki.client))
        assertNotEquals(TlsTestPki.identity(TlsTestPki.client), TlsTestPki.identity(TlsTestPki.second))
        assertEquals(RelayClientIdentity.androidKeyStore("a"), RelayClientIdentity.androidKeyStore("a"))
        assertNotEquals(RelayClientIdentity.androidKeyStore("a"), RelayClientIdentity.androidKeyStore("b"))
        assertNull(RelayClientIdentity.androidKeyStore("a").key(), "a reference has no key until it is read")
    }

    @Test
    fun `U1 source an AndroidKeyStore alias that cannot be read is unavailable and names the alias`() {
        val failure = assertFailsWith<ClientIdentityUnavailableIOException> { AndroidKeyStoreSource("u1-alias").resolve() }
        assertTrue(failure.message!!.startsWith("The client identity u1-alias could not be loaded: "), failure.message)
    }

    @Test
    fun `trust compares certificates as a set, and an empty list is the platform's trust`() {
        val ca = TlsTestPki.ca.certificate
        val other = TlsTestPki.otherCa.certificate
        val both = RelayTlsOptions.Builder().trustedCertificates(listOf(ca, other)).build()
        val reversed = RelayTlsOptions.Builder().trustedCertificates(listOf(other, ca)).build()
        assertEquals(both, reversed)
        assertEquals(both.hashCode(), reversed.hashCode())
        assertNull(RelayTlsOptions.Builder().trustedCertificates(emptyList()).build().trustedCertificates)
        assertEquals(RelayTlsOptions.Builder().build(), RelayTlsOptions.Builder().trustedCertificates(emptyList()).build())
    }

    @Test
    fun `components compare trust only, and setClientIdentity needs TLS options`() {
        val identity = TlsTestPki.identity(TlsTestPki.client)
        val built = RelayComponents.create(OkHttpClient(), true, true, TlsTestPki.options(identity))
        assertTrue(built.hasTlsOptions)
        assertTrue(built.hasSameTrust(TlsTestPki.options(null)), "the identity is not part of the comparison")
        assertFalse(built.hasSameTrust(TlsTestPki.options(identity, anchors = null)))
        assertFalse(built.hasSameTrust(TlsTestPki.options(identity, anchors = listOf(TlsTestPki.otherCa.certificate))))

        val plain = RelayComponents.create(OkHttpClient(), true, true)
        assertFalse(plain.hasTlsOptions)
        assertFalse(plain.hasSameTrust(TlsTestPki.options(null)))
        assertFailsWith<IllegalStateException> { plain.setClientIdentity(identity) }
    }

    @Test
    fun `RelayException's cause constructor keeps the message and the cause`() {
        val cause = IllegalStateException("root")
        val failure = RelayClientCertificateException("handshake_refused", -1, null, "the message", cause)
        assertEquals("the message", failure.message)
        assertEquals(cause, failure.cause)
        assertEquals("", failure.serverMessage)
        assertEquals(-1, failure.statusCode)
    }

    @Test
    fun `the 484 client certificate reasons are registered as stop`() {
        assertEquals(RelayAction.STOP, RelayRegistry.action(484, "client_cert_required"))
        assertEquals(RelayAction.STOP, RelayRegistry.action(484, "client_cert_forbidden"))
        assertTrue(RelayRegistry.reasons(484).containsAll(setOf("authz_revoked", "client_cert_required", "client_cert_forbidden")))
    }
}
