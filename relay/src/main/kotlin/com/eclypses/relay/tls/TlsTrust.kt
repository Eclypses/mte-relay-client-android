package com.eclypses.relay.tls

import java.security.KeyStore
import java.security.cert.X509Certificate
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import okhttp3.OkHttpClient
import okio.ByteString
import okio.ByteString.Companion.toByteString

internal object TlsTrust {

    /** Only [anchors] when given; else the app client's trust manager; else the platform default. */
    fun trustManagerFor(anchors: List<X509Certificate>?, appClient: OkHttpClient?): X509TrustManager {
        if (anchors.isNullOrEmpty()) {
            return appClient?.x509TrustManager ?: platformDefault()
        }
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        anchors.forEachIndexed { index, certificate -> store.setCertificateEntry("anchor-$index", certificate) }
        return trustManagerOf(store)
    }

    /** Equal when both hold the same certificates by DER, in any order; null and empty are equal. */
    fun sameAnchors(a: List<X509Certificate>?, b: List<X509Certificate>?): Boolean = derSet(a) == derSet(b)

    fun derSet(certificates: List<X509Certificate>?): Set<ByteString> =
        certificates.orEmpty().mapTo(HashSet()) { it.encoded.toByteString() }

    private fun platformDefault(): X509TrustManager = trustManagerOf(null)

    private fun trustManagerOf(store: KeyStore?): X509TrustManager {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(store)
        return factory.trustManagers.filterIsInstance<X509TrustManager>().first()
    }
}
