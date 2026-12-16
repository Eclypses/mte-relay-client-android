package com.eclypses.relay

import com.eclypses.relay.session.OkHttpRelayControlPlaneClient
import com.eclypses.relay.streaming.RelayStreamingExecutor
import com.eclypses.relay.tls.Pkcs12Source
import com.eclypses.relay.transport.RelayTlsErrors
import java.io.File
import java.net.InetAddress
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import okhttp3.Dns
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * The control plane rows against the client certificate lab (`.reports/tls-native-lab`), under SunJSSE.
 * Skipped unless the build runs with `-PmtlsLab=<lab folder>`; the lab must be up.
 *
 * ```
 * ./gradlew :relay:testDebugUnitTest -PmtlsLab=C:/.../tls-native-lab --tests '*MtlsLabJvmTest*'
 * ```
 */
class MtlsLabJvmTest {
    private val lab = File(System.getProperty("mtlsLab").orEmpty())
    private val mrsA = "https://localhost:8443"
    private val mrsB = "https://relay.mte.test:8444"

    @BeforeEach
    fun needsLab() = assumeTrue(System.getProperty("mtlsLab").orEmpty().isNotEmpty(), "no -PmtlsLab")

    private val labCa: X509Certificate by lazy {
        File(lab, "tls/ca.crt").inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate }
    }

    private fun identity(file: String) = RelayClientIdentity.pkcs12(File(lab, "tls/$file").readBytes(), "mte-lab".toCharArray())

    // One address per name, so OkHttp has one route and no retry on another.
    private val app = OkHttpClient.Builder().dns(object : Dns {
        override fun lookup(hostname: String) =
            if (hostname == "localhost" || hostname.endsWith(".mte.test")) listOf(InetAddress.getByName("127.0.0.1"))
            else Dns.SYSTEM.lookup(hostname)
    }).build()

    private fun components(identity: RelayClientIdentity?, anchors: List<X509Certificate>? = listOf(labCa)) =
        RelayComponents.create(
            app, true, true,
            RelayTlsOptions.Builder().clientIdentity(identity).trustedCertificates(anchors).build(),
        )

    private fun authenticate(components: RelayComponents, origin: String) =
        (components.sessionLifecycleManager.controlPlaneClient as OkHttpRelayControlPlaneClient).authenticate(origin, null)

    /** A relayed GET through the executor; refusals arrive at discovery, before any pairing. */
    private fun send(components: RelayComponents, origin: String) =
        RelayStreamingExecutor(components).executeBuffered("$origin/echo", "/echo", null, "GET", ByteArray(0), emptyMap(), null)

    @Test
    fun `A discovery with the 3des identity on MRS A`() {
        val auth = authenticate(components(identity("client-3des.p12")), mrsA)
        assertEquals(40, auth.token.raw.size)
    }

    @Test
    fun `R1 no identity on MRS A is handshake_refused, status -1, at discovery`() {
        val c = components(null)
        val refused = assertFailsWith<RelayClientCertificateException> { send(c, mrsA) }
        assertEquals("handshake_refused", refused.reason)
        assertEquals(-1, refused.statusCode)
        assertTrue(c.sessionLifecycleManager.isStopped(mrsA))
        println("R1: ${refused.message}")
    }

    @Test
    fun `R2 no identity on MRS B's dotted name is 484 client_cert_required`() {
        val refused = assertFailsWith<RelayClientCertificateException> { send(components(null), mrsB) }
        assertEquals("client_cert_required", refused.reason)
        assertEquals(484, refused.statusCode)
        println("R2: ${refused.message}")
    }

    @Test
    fun `R3 the second identity on MRS B is 484 client_cert_forbidden`() {
        val refused = assertFailsWith<RelayClientCertificateException> { send(components(identity("second-3des.p12")), mrsB) }
        assertEquals("client_cert_forbidden", refused.reason)
        assertEquals(484, refused.statusCode)
        println("R3: ${refused.message}")
    }

    @Test
    fun `T1 the lab CA as the only anchor connects, and with no anchors the server is untrusted`() {
        authenticate(components(identity("client-3des.p12")), mrsA)
        val untrusted = assertFailsWith<RelayServerCertificateUntrustedException> {
            send(components(identity("client-3des.p12"), anchors = null), mrsA)
        }
        println("T1: ${untrusted.message}")
    }

    @Test
    fun `P1 the JDK loads all three PKCS#12 forms`() {
        for (name in listOf("client.p12", "client-3des.p12", "client-legacy.p12")) {
            val source = Pkcs12Source.parse(File(lab, "tls/$name").readBytes(), "mte-lab".toCharArray())
            assertEquals("client", source.label, name)
        }
    }

    @Test
    fun `R4 revocable is refused at the handshake once revoked`() {
        val c = components(identity("revocable-3des.p12"))
        authenticate(c, mrsA)
        try {
            runLab("revoke.sh", "revocable")
            awaitRefused("revocable")
            val refused = assertFailsWith<RelayClientCertificateException> { send(components(identity("revocable-3des.p12")), mrsA) }
            assertEquals("handshake_refused", refused.reason)
            val again = assertFailsWith<Exception> { authenticate(c, mrsA) }
            assertIs<RelayClientCertificateException>(RelayTlsErrors.toPublic(again))
            println("R4: ${refused.message}")
        } finally {
            runLab("revoke.sh", "--reset")
        }
    }

    /** Runs a lab script in WSL with no shell between, so nothing rewrites the path. */
    private fun runLab(script: String, vararg args: String) {
        val windows = lab.absolutePath.replace('\\', '/')
        val wslPath = "/mnt/" + windows.substring(0, 1).lowercase() + windows.substring(2)
        val process = ProcessBuilder(listOf("wsl.exe", "-u", "trevor", "--", "bash", "$wslPath/$script") + args)
            .redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0, "$script ${args.joinToString(" ")}: $output")
    }

    /** Polls a raw handshake as [name] until MRS A refuses it, so the library call does not race the reload. */
    private fun awaitRefused(name: String) {
        val store = KeyStore.getInstance("PKCS12").apply { File(lab, "tls/$name-3des.p12").inputStream().use { load(it, "mte-lab".toCharArray()) } }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, "mte-lab".toCharArray()) }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null); setCertificateEntry("ca", labCa) })
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            val context = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, trust.trustManagers, null) }
            val refused = runCatching {
                (context.socketFactory.createSocket("127.0.0.1", 8443) as SSLSocket).use { socket ->
                    socket.soTimeout = 5_000
                    socket.startHandshake()
                    socket.outputStream.write("GET /api/mte-relay?frameVersions=2 HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".toByteArray())
                    socket.inputStream.read()
                }
            }.isFailure
            if (refused) return
            Thread.sleep(250)
        }
        throw AssertionError("MRS A still accepts $name 10 s after revoke.sh")
    }
}
