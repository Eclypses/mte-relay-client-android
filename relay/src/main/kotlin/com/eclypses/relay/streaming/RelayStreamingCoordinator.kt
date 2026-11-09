package com.eclypses.relay.streaming

/** Never used by the library; nothing calls a [RelayStreamingCoordinator]. Removed in 5.4.0. */
@Deprecated("Unused by the library; removed in 5.4.0.")
data class RelayStreamingRequest(
    val operationId: String,
    val totalBytes: Long? = null,
)

/**
 * Never used by the library: no relay path starts or cancels through it. Cancel an operation
 * with `Relay.cancelStreamingOperation`. Removed in 5.4.0.
 */
@Deprecated("Unused by the library; use Relay.cancelStreamingOperation. Removed in 5.4.0.")
interface RelayStreamingCoordinator {
    @Suppress("DEPRECATION")
    fun start(request: RelayStreamingRequest)
    fun cancel(operationId: String)
}
