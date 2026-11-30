package com.eclypses.relay.tls

import java.net.Socket
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager

/**
 * Offers one identity, or none, and records on [record] that the server asked for a certificate.
 * Issuers are ignored: the server decides whether the certificate is acceptable.
 */
internal class SingleIdentityKeyManager(
    private val identity: ResolvedIdentity?,
    private val record: HandshakeRecord,
) : X509ExtendedKeyManager() {

    override fun chooseClientAlias(keyType: Array<out String?>?, issuers: Array<out Principal?>?, socket: Socket?): String? =
        choose(keyType)

    // Conscrypt calls this variant for a key manager behind an SSLEngine; the default returns null.
    override fun chooseEngineClientAlias(keyType: Array<out String?>?, issuers: Array<out Principal?>?, engine: SSLEngine?): String? =
        choose(keyType)

    override fun getClientAliases(keyType: String?, issuers: Array<out Principal?>?): Array<String>? =
        if (identity != null && accepts(identity, arrayOf(keyType))) arrayOf(ALIAS) else null

    override fun getServerAliases(keyType: String?, issuers: Array<out Principal?>?): Array<String>? = null

    override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal?>?, socket: Socket?): String? = null

    override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
        if (alias == ALIAS) identity?.chain?.clone() else null

    override fun getPrivateKey(alias: String?): PrivateKey? =
        if (alias == ALIAS) identity?.privateKey else null

    private fun choose(keyTypes: Array<out String?>?): String? {
        record.noteCertificateRequest(System.nanoTime())
        val current = identity ?: return null
        if (!accepts(current, keyTypes)) return null
        record.aliasReturned = true
        return ALIAS
    }

    private fun accepts(identity: ResolvedIdentity, keyTypes: Array<out String?>?): Boolean {
        if (keyTypes == null) return true
        val algorithm = identity.privateKey.algorithm
        return keyTypes.any { type ->
            type != null && (
                type.equals(algorithm, ignoreCase = true) ||
                    type.startsWith("${algorithm}_", ignoreCase = true) ||
                    (algorithm.equals("RSA", ignoreCase = true) && type.equals("RSASSA-PSS", ignoreCase = true))
                )
        }
    }

    private companion object {
        const val ALIAS = "mte-relay-client-identity"
    }
}
