package com.eclypses.relay.tls

import android.content.Context
import android.security.KeyChain
import java.io.ByteArrayInputStream
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.cert.X509Certificate

/** A private key and its chain, leaf first, ready for one handshake. */
internal class ResolvedIdentity(
    val privateKey: PrivateKey,
    val chain: Array<X509Certificate>,
    val label: String,
)

/** Where a client identity comes from. [resolve] runs before every new connection. */
internal interface IdentitySource {
    val label: String

    @Throws(ClientIdentityUnavailableIOException::class)
    fun resolve(): ResolvedIdentity

    /** SHA-256 hex of the leaf DER, or null while it is unknown. */
    fun key(): String?
}

/** The identity could not be loaded, so no connection was attempted with it. */
internal class ClientIdentityUnavailableIOException(
    val label: String,
    cause: Throwable?,
    detail: String = cause?.message ?: cause?.javaClass?.simpleName ?: "unknown cause",
) : IOException("The client identity $label could not be loaded: ${detail.trimEnd('.')}.", cause)

/** A PKCS#12 file that could not be read, with the text every platform shows for it. */
internal class Pkcs12Exception(message: String, cause: Throwable?) : Exception(message, cause)

/** A PKCS#12 identity, parsed once when it is created. */
internal class Pkcs12Source private constructor(private val identity: ResolvedIdentity) : IdentitySource {
    private val leafDer: ByteArray = identity.chain[0].encoded

    override val label: String get() = identity.label

    override fun resolve(): ResolvedIdentity = identity

    override fun key(): String = sha256Hex(leafDer)

    override fun equals(other: Any?): Boolean = other is Pkcs12Source && leafDer.contentEquals(other.leafDer)

    override fun hashCode(): Int = leafDer.contentHashCode()

    companion object {
        const val NO_KEY = "The PKCS#12 data holds no private key with its certificate."

        fun readFailure(detail: String): String =
            "Could not read the PKCS#12 data ($detail). The password may be wrong, or the file may use PBES2 " +
                "or AES encryption or a SHA256 MAC, which older iOS and Android versions cannot read. Export it " +
                "with: openssl pkcs12 -export -certpbe PBE-SHA1-3DES -keypbe PBE-SHA1-3DES -macalg sha1 " +
                "-in client.crt -inkey client.key -certfile ca.crt -out client.p12"

        /** Copies [password] and zeroes the copy; the caller's array is left alone. */
        @Throws(Pkcs12Exception::class)
        fun parse(data: ByteArray, password: CharArray): Pkcs12Source {
            val secret = password.copyOf()
            try {
                val store = try {
                    KeyStore.getInstance("PKCS12").apply { load(ByteArrayInputStream(data), secret) }
                } catch (e: IOException) {
                    throw Pkcs12Exception(readFailure(detailOf(e)), e)
                } catch (e: GeneralSecurityException) {
                    throw Pkcs12Exception(readFailure(detailOf(e)), e)
                }
                for (alias in store.aliases().toList()) {
                    if (!store.isKeyEntry(alias)) continue
                    val key = try {
                        store.getKey(alias, secret)
                    } catch (e: GeneralSecurityException) {
                        throw Pkcs12Exception(readFailure(detailOf(e)), e)
                    } as? PrivateKey ?: continue
                    val chain = store.getCertificateChain(alias)?.filterIsInstance<X509Certificate>()
                    if (chain.isNullOrEmpty()) continue
                    return Pkcs12Source(ResolvedIdentity(key, chain.toTypedArray(), alias))
                }
                throw Pkcs12Exception(NO_KEY, null)
            } finally {
                secret.fill('\u0000')
            }
        }

        private fun detailOf(e: Throwable): String = e.message ?: e.javaClass.simpleName
    }
}

/** An Android KeyChain alias, read per connection; the app must hold a grant for it. */
internal class KeyChainSource(private val context: Context, val alias: String) : IdentitySource {
    @Volatile
    private var lastKey: String? = null

    override val label: String get() = alias

    override fun resolve(): ResolvedIdentity {
        val key: PrivateKey?
        val chain: Array<X509Certificate>?
        try {
            key = KeyChain.getPrivateKey(context, alias)
            chain = KeyChain.getCertificateChain(context, alias)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ClientIdentityUnavailableIOException(alias, e)
        } catch (e: Exception) {
            throw ClientIdentityUnavailableIOException(alias, e)
        }
        if (key == null || chain.isNullOrEmpty()) {
            throw ClientIdentityUnavailableIOException(
                alias,
                null,
                "KeyChain has no key and certificate under this alias, or the app holds no grant for it",
            )
        }
        lastKey = sha256Hex(chain[0].encoded)
        return ResolvedIdentity(key, chain, alias)
    }

    override fun key(): String? = lastKey

    override fun equals(other: Any?): Boolean = other is KeyChainSource && alias == other.alias

    override fun hashCode(): Int = 31 * KeyChainSource::class.hashCode() + alias.hashCode()
}

/** An app private AndroidKeyStore PrivateKeyEntry, read per connection. */
internal class AndroidKeyStoreSource(val alias: String) : IdentitySource {
    @Volatile
    private var lastKey: String? = null

    override val label: String get() = alias

    override fun resolve(): ResolvedIdentity {
        val entry = try {
            KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }.getEntry(alias, null)
        } catch (e: Exception) {
            throw ClientIdentityUnavailableIOException(alias, e)
        }
        val privateEntry = entry as? KeyStore.PrivateKeyEntry
            ?: throw ClientIdentityUnavailableIOException(alias, null, "AndroidKeyStore has no private key entry under this alias")
        val chain = privateEntry.certificateChain?.filterIsInstance<X509Certificate>().orEmpty()
        if (chain.isEmpty()) {
            throw ClientIdentityUnavailableIOException(alias, null, "the AndroidKeyStore entry carries no X.509 certificate")
        }
        lastKey = sha256Hex(chain[0].encoded)
        return ResolvedIdentity(privateEntry.privateKey, chain.toTypedArray(), alias)
    }

    override fun key(): String? = lastKey

    override fun equals(other: Any?): Boolean = other is AndroidKeyStoreSource && alias == other.alias

    override fun hashCode(): Int = 31 * AndroidKeyStoreSource::class.hashCode() + alias.hashCode()

    private companion object {
        const val ANDROID_KEY_STORE = "AndroidKeyStore"
    }
}

internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
