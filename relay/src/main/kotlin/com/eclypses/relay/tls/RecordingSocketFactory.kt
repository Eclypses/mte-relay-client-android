package com.eclypses.relay.tls

import java.net.InetAddress
import java.net.Socket
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

/**
 * Resolves the identity and builds a fresh SSLContext for every socket, so no TLS session is ever
 * resumed, and registers a [HandshakeRecord] for each one with [TlsCallScope], per endpoint and per socket.
 */
internal class RecordingSocketFactory(
    private val source: IdentitySource?,
    private val trustManager: X509TrustManager,
) : SSLSocketFactory() {
    private val lastByEndpoint = ConcurrentHashMap<String, HandshakeRecord>()
    private val bySocket: MutableMap<Socket, HandshakeRecord> = Collections.synchronizedMap(WeakHashMap())

    private val defaults: SSLSocketFactory by lazy {
        SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustManager), null) }.socketFactory
    }

    /** The newest record for [host]:[port] created at or after [sinceNanos], if any. */
    fun lastRecord(host: String, port: Int, sinceNanos: Long): HandshakeRecord? =
        lastByEndpoint[endpoint(host, port)]?.takeIf { it.createdAtNanos - sinceNanos >= 0 }

    /** The record of [socket], when this factory created it. */
    fun recordOf(socket: Socket): HandshakeRecord? = bySocket[socket]

    private fun open(host: String?, port: Int, create: (SSLSocketFactory) -> Socket): Socket {
        val identity = source?.resolve()
        val record = HandshakeRecord(host, port, System.nanoTime(), hasIdentity = source != null)
        val context = SSLContext.getInstance("TLS")
        context.init(arrayOf(SingleIdentityKeyManager(identity, record)), arrayOf(trustManager), null)
        if (host != null) lastByEndpoint[endpoint(host, port)] = record
        TlsCallScope.note(record)
        return create(context.socketFactory).also { bySocket[it] = record }
    }

    override fun createSocket(socket: Socket, host: String, port: Int, autoClose: Boolean): Socket =
        open(host, port) { it.createSocket(socket, host, port, autoClose) }

    override fun createSocket(host: String, port: Int): Socket =
        open(host, port) { it.createSocket(host, port) }

    override fun createSocket(host: String, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        open(host, port) { it.createSocket(host, port, localHost, localPort) }

    override fun createSocket(address: InetAddress, port: Int): Socket =
        open(address.hostAddress, port) { it.createSocket(address, port) }

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        open(address.hostAddress, port) { it.createSocket(address, port, localAddress, localPort) }

    override fun createSocket(): Socket = open(null, -1) { it.createSocket() }

    override fun getDefaultCipherSuites(): Array<String> = defaults.defaultCipherSuites

    override fun getSupportedCipherSuites(): Array<String> = defaults.supportedCipherSuites

    private fun endpoint(host: String, port: Int) = "${host.lowercase()}:$port"
}
