package com.eclypses.relay.transport

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Where a relay call gets its OkHttp client: one fixed client, or the current TLS generation's control
 * plane or streaming client, whose failures [RelayTlsState.execute] classifies.
 */
internal class RelayHttp private constructor(
    private val fixed: OkHttpClient?,
    private val tls: RelayTlsState?,
    private val streaming: Boolean,
) {
    val client: OkHttpClient
        get() = fixed ?: pick(requireNotNull(tls).clients())

    /** Sends [request]; [onCall] sees the call before it runs, to register a cancel. */
    fun execute(request: Request, onCall: (Call) -> Unit = {}): Response {
        if (tls == null) {
            val call = requireNotNull(fixed).newCall(request)
            onCall(call)
            return call.execute()
        }
        val clients = tls.clients()
        val call = pick(clients).newCall(request)
        onCall(call)
        return tls.execute(call, clients)
    }

    private fun pick(clients: RelayTlsState.Clients): OkHttpClient =
        if (streaming) clients.streaming else clients.controlPlane

    companion object {
        fun of(client: OkHttpClient): RelayHttp = RelayHttp(client, null, false)

        fun controlPlane(tls: RelayTlsState): RelayHttp = RelayHttp(null, tls, streaming = false)

        fun streaming(tls: RelayTlsState): RelayHttp = RelayHttp(null, tls, streaming = true)
    }
}
