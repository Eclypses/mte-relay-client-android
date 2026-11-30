package com.eclypses.relay.tls

import javax.net.ssl.X509TrustManager

/**
 * One identity and trust in force. Its [factory] is new per generation, so OkHttp pools its
 * connections apart from every other generation's and never hands an old identity's to a new call.
 */
internal class TlsGeneration(
    val number: Long,
    val source: IdentitySource?,
    val trustManager: X509TrustManager,
    val factory: RecordingSocketFactory = RecordingSocketFactory(source, trustManager),
)
