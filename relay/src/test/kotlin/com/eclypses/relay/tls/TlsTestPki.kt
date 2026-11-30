package com.eclypses.relay.tls

import com.eclypses.relay.RelayClientIdentity
import com.eclypses.relay.RelayTlsOptions
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.Socket
import java.security.AlgorithmConstraints
import java.security.AlgorithmParameters
import java.security.CryptoPrimitive
import java.security.Key
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager
import okhttp3.Protocol
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate

/** A throwaway PKI for the in process mutual TLS rows: a CA, a server for localhost, and client identities. */
internal object TlsTestPki {
    const val PASSWORD = "mte-test"

    val ca: HeldCertificate = HeldCertificate.Builder().certificateAuthority(0).commonName("test ca").build()
    val otherCa: HeldCertificate = HeldCertificate.Builder().certificateAuthority(0).commonName("other ca").build()
    val server: HeldCertificate = HeldCertificate.Builder()
        .commonName("localhost")
        .addSubjectAlternativeName("localhost")
        .addSubjectAlternativeName("127.0.0.1")
        .signedBy(ca)
        .build()
    val client: HeldCertificate = clientCert("client", ca)
    val second: HeldCertificate = clientCert("second", ca)
    val otherCaClient: HeldCertificate = clientCert("other-ca-client", otherCa)

    /** An Ed25519 identity, for a server that leaves EdDSA out of its certificate request. */
    val edClient: HeldCertificate = HeldCertificate.Builder()
        .keyPair(KeyPairGenerator.getInstance("Ed25519").generateKeyPair())
        .commonName("ed-client")
        .addSubjectAlternativeName("ed-client.mte.test")
        .signedBy(ca)
        .build()

    private fun clientCert(name: String, issuer: HeldCertificate) =
        HeldCertificate.Builder().commonName(name).addSubjectAlternativeName("$name.mte.test").signedBy(issuer).build()

    /** PKCS#12 bytes as the JDK writes them (PBES2 and AES under JDK 17), with the issuing CA in the chain. */
    fun pkcs12(held: HeldCertificate, issuer: HeldCertificate = ca, alias: String = "client"): ByteArray {
        val store = KeyStore.getInstance("PKCS12").apply { load(null, null) }
        store.setKeyEntry(alias, held.keyPair.private, PASSWORD.toCharArray(), arrayOf(held.certificate, issuer.certificate))
        return ByteArrayOutputStream().also { store.store(it, PASSWORD.toCharArray()) }.toByteArray()
    }

    fun identity(held: HeldCertificate, issuer: HeldCertificate = ca): RelayClientIdentity =
        RelayClientIdentity.pkcs12(pkcs12(held, issuer), PASSWORD.toCharArray())

    fun options(identity: RelayClientIdentity?, anchors: List<X509Certificate>? = listOf(ca.certificate)): RelayTlsOptions =
        RelayTlsOptions.Builder().clientIdentity(identity).trustedCertificates(anchors).build()

    /**
     * A MockWebServer on TLS whose trust manager counts full handshakes and refuses the leaves in [refuse].
     * [withoutKeyTypes] are signature algorithms its certificate request leaves out.
     */
    fun server(
        protocols: List<Protocol> = listOf(Protocol.HTTP_1_1),
        refuse: Set<X509Certificate> = emptySet(),
        withoutKeyTypes: Set<String> = emptySet(),
    ): TlsServer {
        val certificates = HandshakeCertificates.Builder()
            .heldCertificate(server, ca.certificate)
            .addTrustedCertificate(ca.certificate)
            .build()
        val trust = CountingTrustManager(certificates.trustManager, refuse)
        val context = SSLContext.getInstance("TLS").apply { init(arrayOf(certificates.keyManager), arrayOf(trust), null) }
        val mock = MockWebServer()
        mock.protocols = protocols
        val factory = if (withoutKeyTypes.isEmpty()) context.socketFactory else Narrowed(context.socketFactory, withoutKeyTypes)
        mock.useHttps(factory, false)
        return TlsServer(mock, trust)
    }

    class TlsServer(val mock: MockWebServer, val trust: CountingTrustManager)

    /** Server sockets whose algorithm constraints refuse every algorithm named in [refused]. */
    private class Narrowed(private val delegate: SSLSocketFactory, private val refused: Set<String>) : SSLSocketFactory() {
        private val constraints = object : AlgorithmConstraints {
            private fun bans(name: String?) = name != null && refused.any { name.contains(it, ignoreCase = true) }
            override fun permits(primitives: MutableSet<CryptoPrimitive>?, algorithm: String?, parameters: AlgorithmParameters?) =
                !bans(algorithm)
            override fun permits(primitives: MutableSet<CryptoPrimitive>?, key: Key?) = !bans(key?.algorithm)
            override fun permits(
                primitives: MutableSet<CryptoPrimitive>?,
                algorithm: String?,
                key: Key?,
                parameters: AlgorithmParameters?,
            ) = !bans(algorithm) && !bans(key?.algorithm)
        }

        private fun narrow(socket: Socket): Socket {
            val ssl = socket as SSLSocket
            ssl.sslParameters = ssl.sslParameters.apply { algorithmConstraints = constraints }
            return ssl
        }

        override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket =
            narrow(delegate.createSocket(s, host, port, autoClose))
        override fun createSocket(host: String?, port: Int): Socket = narrow(delegate.createSocket(host, port))
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            narrow(delegate.createSocket(host, port, localHost, localPort))
        override fun createSocket(host: InetAddress?, port: Int): Socket = narrow(delegate.createSocket(host, port))
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            narrow(delegate.createSocket(address, port, localAddress, localPort))
        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
    }

    /** Counts `checkClientTrusted`, which only a full handshake that carried a client certificate reaches. */
    class CountingTrustManager(
        private val delegate: X509TrustManager,
        private val refuse: Set<X509Certificate>,
    ) : X509ExtendedTrustManager() {
        val verifications = AtomicInteger()
        val leaves: MutableList<X509Certificate> = Collections.synchronizedList(ArrayList())

        private fun verify(chain: Array<out X509Certificate>, authType: String) {
            verifications.incrementAndGet()
            leaves += chain[0]
            if (chain[0] in refuse) throw CertificateException("refused by the test server")
            delegate.checkClientTrusted(chain, authType)
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = verify(chain, authType)
        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String, socket: Socket?) = verify(chain, authType)
        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String, engine: SSLEngine?) = verify(chain, authType)
        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) = delegate.checkServerTrusted(chain, authType)
        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String, socket: Socket?) = delegate.checkServerTrusted(chain, authType)
        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String, engine: SSLEngine?) = delegate.checkServerTrusted(chain, authType)
        override fun getAcceptedIssuers(): Array<X509Certificate> = delegate.acceptedIssuers
    }
}
