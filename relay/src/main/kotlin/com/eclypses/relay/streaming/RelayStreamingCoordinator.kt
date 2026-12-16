package com.eclypses.relay.streaming

/**
 * Never used by the library; nothing calls a [RelayStreamingCoordinator]. Will be removed in a
 * future major version.
 */
@Deprecated("Unused by the library; will be removed in a future major version.")
data class RelayStreamingRequest(
    val operationId: String,
    val totalBytes: Long? = null,
)

/**
 * Never used by the library: no relay path starts or cancels through it. Cancel an operation
 * with `Relay.cancelStreamingOperation`. Will be removed in a future major version.
 */
@Deprecated(
    "Unused by the library; use Relay.cancelStreamingOperation. Will be removed in a future major version.",
)
interface RelayStreamingCoordinator {
    @Suppress("DEPRECATION")
    fun start(request: RelayStreamingRequest)
    fun cancel(operationId: String)
}
