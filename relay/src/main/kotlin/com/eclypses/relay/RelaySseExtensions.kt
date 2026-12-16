package com.eclypses.relay

import okhttp3.Request

class RelaySseStreamHandle internal constructor(
    private val relay: Relay,
    val streamId: String,
) {
    fun cancel(): Boolean = relay.cancelEventStream(streamId)
}

/**
 * Opens an event stream with a callback per event. [onFailure] receives the TLS failures that come with
 * no HTTP reply; by default it calls [onError] with status -1, as `RelaySseListener.onFailure` does.
 */
@JvmOverloads
fun Relay.openEventStream(
    request: Request,
    unencryptedHeaders: Array<String>? = null,
    pathnamePrefix: String? = null,
    onOpened: (streamId: String, statusCode: Int, responseHeaders: Map<String, List<String>>) -> Unit = { _, _, _ -> },
    onData: (streamId: String, data: ByteArray) -> Unit,
    onCompleted: (streamId: String) -> Unit = {},
    onCancelled: (streamId: String) -> Unit = {},
    onError: (streamId: String, statusCode: Int, errorMessage: String, responseHeaders: Map<String, List<String>>?) -> Unit = { _, _, _, _ -> },
    onFailure: (streamId: String, cause: Throwable) -> Unit = failureAsError(onError),
): RelaySseStreamHandle {
    val listener = eventStreamListener(onOpened, onData, onCompleted, onCancelled, onError, onFailure)
    val streamId = startEventStream(request, unencryptedHeaders, pathnamePrefix, listener)
    return RelaySseStreamHandle(this, streamId)
}

/** The default `onFailure`: [onError] with status -1 and the cause's message. */
internal fun failureAsError(
    onError: (streamId: String, statusCode: Int, errorMessage: String, responseHeaders: Map<String, List<String>>?) -> Unit,
): (streamId: String, cause: Throwable) -> Unit = { id, cause -> onError(id, -1, cause.message ?: "", null) }

internal fun eventStreamListener(
    onOpened: (streamId: String, statusCode: Int, responseHeaders: Map<String, List<String>>) -> Unit,
    onData: (streamId: String, data: ByteArray) -> Unit,
    onCompleted: (streamId: String) -> Unit,
    onCancelled: (streamId: String) -> Unit,
    onError: (streamId: String, statusCode: Int, errorMessage: String, responseHeaders: Map<String, List<String>>?) -> Unit,
    onFailure: (streamId: String, cause: Throwable) -> Unit,
): RelaySseListener = object : RelaySseListener {
    override fun onOpened(
        streamId: String,
        statusCode: Int,
        responseHeaders: Map<String, List<String>>,
    ) {
        onOpened(streamId, statusCode, responseHeaders)
    }

    override fun onData(streamId: String, data: ByteArray) {
        onData(streamId, data)
    }

    override fun onCompleted(streamId: String) {
        onCompleted(streamId)
    }

    override fun onCancelled(streamId: String) {
        onCancelled(streamId)
    }

    override fun onError(
        streamId: String,
        statusCode: Int,
        errorMessage: String,
        responseHeaders: Map<String, List<String>>?,
    ) {
        onError(streamId, statusCode, errorMessage, responseHeaders)
    }

    override fun onFailure(streamId: String, cause: Throwable) {
        onFailure(streamId, cause)
    }
}
