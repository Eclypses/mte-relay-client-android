package com.eclypses.relay

import android.content.Context
import com.eclypses.relay.tls.AndroidKeyStoreSource
import com.eclypses.relay.tls.IdentitySource
import com.eclypses.relay.tls.KeyChainSource
import com.eclypses.relay.tls.Pkcs12Exception
import com.eclypses.relay.tls.Pkcs12Source
import com.eclypses.relay.tls.ResolvedIdentity

/**
 * The client certificate and private key the relay presents when a server asks for one. Build it
 * with [pkcs12], [keyChain] or [androidKeyStore] and pass it in [RelayTlsOptions].
 */
class RelayClientIdentity private constructor(internal val source: IdentitySource) {

    internal fun resolve(): ResolvedIdentity = source.resolve()

    /** SHA-256 hex of the leaf certificate, or null for a reference not read yet. */
    internal fun key(): String? = source.key()

    override fun equals(other: Any?): Boolean = other is RelayClientIdentity && source == other.source

    override fun hashCode(): Int = source.hashCode()

    override fun toString(): String = "RelayClientIdentity(${source.label})"

    companion object {
        /**
         * A PKCS#12 file's bytes and password. Parses at once and keeps the key and chain. Copies
         * [password], zeroes the copy, and never touches the caller's array.
         *
         * @throws RelayException when the data cannot be read or holds no private key.
         */
        @JvmStatic
        @Throws(RelayException::class)
        fun pkcs12(data: ByteArray, password: CharArray): RelayClientIdentity =
            try {
                RelayClientIdentity(Pkcs12Source.parse(data, password))
            } catch (failure: Pkcs12Exception) {
                throw RelayException(failure.message, failure)
            }

        /**
         * An alias in Android KeyChain (user or MDM installed). The app must hold a grant, from
         * `KeyChain.choosePrivateKeyAlias` or a device policy. Read again for every new connection.
         */
        @JvmStatic
        fun keyChain(context: Context, alias: String): RelayClientIdentity =
            RelayClientIdentity(KeyChainSource(context.applicationContext ?: context, alias))

        /** An app private AndroidKeyStore `PrivateKeyEntry`, read again for every new connection. */
        @JvmStatic
        fun androidKeyStore(alias: String): RelayClientIdentity =
            RelayClientIdentity(AndroidKeyStoreSource(alias))
    }
}
