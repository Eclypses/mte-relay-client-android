package com.eclypses.relay.tls

import com.eclypses.mte.wire.PairId
import com.eclypses.mte.wire.Token
import com.eclypses.relay.RelayClientSettings
import com.eclypses.relay.session.RelayAuthResponse
import com.eclypses.relay.session.RelayControlPlaneClient
import com.eclypses.relay.session.RelayPairMaterial
import com.eclypses.relay.session.RelayPairingResult
import com.eclypses.relay.session.RelayRuntimePair
import com.eclypses.relay.session.RelaySessionLifecycleManager
import com.eclypses.relay.session.RelaySessionManager
import com.eclypses.relay.session.testDiscovery
import com.eclypses.relay.session.testPairId
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** A pair whose codec is the identity, so no native MTE is needed. */
internal class IdentityPair(override val pairId: PairId) : RelayRuntimePair {
    override fun encode(payload: ByteArray) = payload
    override fun decode(payload: ByteArray) = payload
}

/** A control plane that answers from memory, or fails with [failWith] when it is set. */
internal class FakeControlPlane : RelayControlPlaneClient {
    val authenticateCalls = AtomicInteger()
    val pairCalls = AtomicInteger()
    val keepAliveCalls = AtomicInteger()
    val presentedTokens: MutableList<Token?> = java.util.Collections.synchronizedList(ArrayList())

    @Volatile
    var failWith: Throwable? = null

    @Volatile
    var failKeepAliveWith: Throwable? = null

    @Volatile
    var discovery: com.eclypses.mte.wire.Discovery = testDiscovery()

    /** When set, tokens carry this issued-at, so a discovery with `tokenMaxAgeSeconds` ages them. */
    @Volatile
    var issuedAtSeconds: Long? = null

    /** Runs inside each auth, before it answers. */
    @Volatile
    var duringAuthenticate: () -> Unit = {}

    override fun authenticate(origin: String, existingToken: Token?): RelayAuthResponse {
        val n = authenticateCalls.incrementAndGet()
        presentedTokens += existingToken
        duringAuthenticate()
        failWith?.let { throw it }
        val issuedAt = issuedAtSeconds ?: return RelayAuthResponse(Token(ByteArray(40) { (it + n).toByte() }), discovery)
        val raw = ByteArray(16) { (it + n).toByte() } + java.nio.ByteBuffer.allocate(8).putLong(issuedAt).array() + ByteArray(16)
        return RelayAuthResponse(Token(raw), discovery)
    }

    override fun pair(origin: String, token: Token, pairPoolSize: Int, sequenceWindow: Int, timeWindow: Long): RelayPairingResult {
        val n = pairCalls.incrementAndGet()
        failWith?.let { throw it }
        val ids = (1..pairPoolSize).map { testPairId("p$n-$it") }
        return RelayPairingResult(
            ids.map { RelayPairMaterial(it, 1L, 2L, byteArrayOf(1), byteArrayOf(2), "e-${it.text}", "d-${it.text}") },
            ids.map { IdentityPair(it) },
        )
    }

    override fun keepAlive(origin: String, token: Token, drop: List<PairId>) {
        keepAliveCalls.incrementAndGet()
        (failKeepAliveWith ?: failWith)?.let { throw it }
    }
}

/** Runs one-shot tasks (the refill) as usual and holds each periodic one (the keep-alive) for [tick]. */
internal class TickScheduler : ScheduledThreadPoolExecutor(1, { r -> Thread(r, "test-keepalive").apply { isDaemon = true } }) {
    @Volatile
    private var periodic: Runnable? = null

    override fun scheduleAtFixedRate(command: Runnable, initialDelay: Long, period: Long, unit: TimeUnit): ScheduledFuture<*> {
        periodic = command
        return schedule({}, 1, TimeUnit.DAYS)
    }

    /** Runs the keep-alive tick now, on the calling thread. */
    fun tick() = requireNotNull(periodic) { "no keep-alive scheduled" }.run()
}

internal fun RelaySessionLifecycleManager.loopActive(origin: String): Boolean =
    describeKeepAlive(origin).contains("Loop active: true")

/** A lifecycle on [scheduler] and a monotonic clock, with [pairs] pairs and a minimum of the same. */
internal fun testLifecycle(
    controlPlane: RelayControlPlaneClient,
    origin: String,
    pairs: Int = 2,
    keepAliveSeconds: Int = 60,
    identityKey: () -> String? = { null },
    resolveIdentity: () -> Unit = {},
    scheduler: ScheduledExecutorService = TickScheduler(),
    clockMillis: () -> Long = { System.nanoTime() / 1_000_000 },
): Pair<RelaySessionManager, RelaySessionLifecycleManager> {
    val sessions = RelaySessionManager()
    val lifecycle = RelaySessionLifecycleManager(
        sessionManager = sessions,
        controlPlaneClient = controlPlane,
        keepAliveScheduler = scheduler,
        elapsedRealtimeMillis = clockMillis,
        identityKey = identityKey,
        resolveIdentity = resolveIdentity,
    )
    lifecycle.updateSettings(
        origin,
        RelayClientSettings.Builder()
            .setMinPairs(pairs).setBasePairs(pairs).setMaxPairs(pairs + 4)
            .setKeepAliveIntervalSeconds(keepAliveSeconds)
            .build(),
    )
    return sessions to lifecycle
}

/** Polls [condition] for up to [millis]. */
internal fun eventually(millis: Long = 3_000, condition: () -> Boolean): Boolean {
    val deadline = System.nanoTime() + millis * 1_000_000
    while (System.nanoTime() < deadline) {
        if (condition()) return true
        Thread.sleep(20)
    }
    return condition()
}
