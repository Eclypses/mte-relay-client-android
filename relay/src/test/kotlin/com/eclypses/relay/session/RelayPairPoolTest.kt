package com.eclypses.relay.session

import com.eclypses.mte.wire.PairId
import com.eclypses.mte.wire.RelayError
import com.eclypses.mte.wire.Token
import com.eclypses.relay.RelayClientSettings
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

/** The pool's checkout rules: a free pair, else a new one up to maxPairs, else a bounded wait. */
class RelayPairPoolTest {

    private val origin = "https://relay.example"

    private class CountingControlPlane : RelayControlPlaneClient {
        val pairCalls = AtomicInteger()
        val issued = AtomicInteger()
        @Volatile var refuseWith: RelayError? = null
        /** When set, a pairing holds here, so a test can act while one is on the wire. */
        @Volatile var holdPairing: CountDownLatch? = null
        @Volatile var pairingStarted: CountDownLatch? = null
        @Volatile var token = Token(ByteArray(40) { 1 })

        override fun authenticate(origin: String, existingToken: Token?) =
            RelayAuthResponse(token, testDiscovery())

        override fun pair(
            origin: String,
            token: Token,
            pairPoolSize: Int,
            sequenceWindow: Int,
            timeWindow: Long,
        ): RelayPairingResult {
            pairCalls.incrementAndGet()
            refuseWith?.let { throw RelayControlPlaneException(it, it.code, "refused: ${it.reason}") }
            pairingStarted?.countDown()
            holdPairing?.await(5, TimeUnit.SECONDS)
            val materials = (1..pairPoolSize).map {
                val id = testPairId("p${issued.incrementAndGet()}")
                RelayPairMaterial(id, 1, 2, ByteArray(1), ByteArray(1), "e", "d")
            }
            return RelayPairingResult(
                materials,
                materials.map { material ->
                    object : RelayRuntimePair {
                        override val pairId: PairId = material.pairId
                        override fun encode(payload: ByteArray) = payload
                        override fun decode(payload: ByteArray) = payload
                    }
                },
            )
        }

        override fun keepAlive(origin: String, token: Token, drop: List<PairId>) = Unit
    }

    private fun readyPool(
        controlPlane: CountingControlPlane,
        min: Int = 1,
        base: Int = 2,
        max: Int = 4,
        waitSeconds: Double = 0.05,
    ): Pair<RelaySessionManager, RelaySessionLifecycleManager> {
        val sessions = RelaySessionManager()
        val lifecycle = RelaySessionLifecycleManager(sessions, controlPlane)
        lifecycle.updateSettings(
            origin,
            RelayClientSettings.Builder()
                .setMinPairs(min)
                .setBasePairs(base)
                .setMaxPairs(max)
                .setAcquisitionWaitTime(waitSeconds)
                .build(),
        )
        lifecycle.ensureReady(origin)
        return sessions to lifecycle
    }

    @Test
    fun freePairIsUsedWithoutPairing() {
        val controlPlane = CountingControlPlane()
        val (_, lifecycle) = readyPool(controlPlane, base = 2)
        val pairingsForThePool = controlPlane.pairCalls.get()

        lifecycle.acquirePair(origin)

        assertEquals(pairingsForThePool, controlPlane.pairCalls.get())
    }

    @Test
    fun twoRequestsNeverHoldTheSamePair() {
        val controlPlane = CountingControlPlane()
        val (_, lifecycle) = readyPool(controlPlane, base = 2)

        assertNotEquals(lifecycle.acquirePair(origin).pairId, lifecycle.acquirePair(origin).pairId)
    }

    @Test
    fun poolGrowsOnDemandToMaxPairsThenFailsWithATypedError() {
        val controlPlane = CountingControlPlane()
        val (sessions, lifecycle) = readyPool(controlPlane, base = 2, max = 4)

        repeat(4) { lifecycle.acquirePair(origin) }

        assertEquals(4, sessions.getOrCreate(origin).runtimePairCount())
        val failure = assertFailsWith<RelayPairCapacityExhaustedException> { lifecycle.acquirePair(origin) }
        assertEquals(4, failure.maxPairs)
        assertEquals(4, sessions.getOrCreate(origin).runtimePairCount())
    }

    @Test
    fun aReleasedPairWakesAWaitingRequest() {
        val controlPlane = CountingControlPlane()
        val (_, lifecycle) = readyPool(controlPlane, min = 1, base = 1, max = 1, waitSeconds = 10.0)
        val held = lifecycle.acquirePair(origin)
        val waiter = Executors.newSingleThreadExecutor()
        val started = System.nanoTime()
        val next = waiter.submit<RelayRuntimePair> { lifecycle.acquirePair(origin) }

        Thread.sleep(100)
        lifecycle.releasePair(origin, held.pairId)

        assertEquals(held.pairId, next.get(5, TimeUnit.SECONDS).pairId)
        assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started) < 5, "must not wait out the full window")
        waiter.shutdownNow()
    }

    @Test
    fun aRefusedPairLimitStopsGrowingAndWaitsForAPair() {
        val controlPlane = CountingControlPlane()
        val (_, lifecycle) = readyPool(controlPlane, min = 1, base = 1, max = 4, waitSeconds = 10.0)
        val held = lifecycle.acquirePair(origin)
        controlPlane.refuseWith = RelayError(490, "pair_limit")
        val waiter = Executors.newSingleThreadExecutor()
        val next = waiter.submit<RelayRuntimePair> { lifecycle.acquirePair(origin) }

        Thread.sleep(100)
        lifecycle.releasePair(origin, held.pairId)

        assertEquals(held.pairId, next.get(5, TimeUnit.SECONDS).pairId)
        waiter.shutdownNow()
    }

    @Test
    fun anyOtherPairingFailureReachesTheCaller() {
        val controlPlane = CountingControlPlane()
        val (_, lifecycle) = readyPool(controlPlane, min = 1, base = 1, max = 4)
        lifecycle.acquirePair(origin)
        controlPlane.refuseWith = RelayError(490, "profile_mismatch")

        val failure = assertFailsWith<RelayControlPlaneException> { lifecycle.acquirePair(origin) }

        assertEquals("profile_mismatch", failure.error.reason)
    }

    @Test
    fun poolRefillsToMinPairsInTheBackground() {
        val controlPlane = CountingControlPlane()
        val (sessions, lifecycle) = readyPool(controlPlane, min = 2, base = 2, max = 6)
        val session = sessions.getOrCreate(origin)

        lifecycle.acquirePair(origin)

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (session.availableRuntimePairCount() < 2 && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals(2, session.availableRuntimePairCount())
    }

    @Test
    fun aPairingForAReplacedClientIsNotAdopted() {
        val controlPlane = CountingControlPlane()
        val (sessions, lifecycle) = readyPool(controlPlane, min = 1, base = 1, max = 2)
        val session = sessions.getOrCreate(origin)
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        controlPlane.holdPairing = release
        controlPlane.pairingStarted = started

        lifecycle.acquirePair(origin)   // takes the only pair, which starts a refill

        assertTrue(started.await(5, TimeUnit.SECONDS))
        session.setToken(Token(ByteArray(40) { 2 }))
        release.countDown()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (session.reservedPairSlotCount() > 0 && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals(0, session.reservedPairSlotCount())
        assertEquals(1, session.runtimePairCount(), "the refill belonged to the old client id")
    }

    @Test
    fun concurrentRequestsStayWithinMaxPairsAndNeverShare() {
        val controlPlane = CountingControlPlane()
        val (sessions, lifecycle) = readyPool(controlPlane, min = 1, base = 2, max = 6, waitSeconds = 5.0)
        val inUse = ConcurrentHashMap.newKeySet<PairId>()
        val shared = AtomicInteger()
        val threads = Executors.newFixedThreadPool(24)
        val done = CountDownLatch(240)

        repeat(240) {
            threads.execute {
                val pair = lifecycle.acquirePair(origin)
                if (!inUse.add(pair.pairId)) shared.incrementAndGet()
                Thread.sleep(1)
                inUse.remove(pair.pairId)
                lifecycle.releasePair(origin, pair.pairId)
                done.countDown()
            }
        }

        assertTrue(done.await(30, TimeUnit.SECONDS))
        threads.shutdownNow()
        assertEquals(0, shared.get(), "a pair was held by two requests at once")
        assertTrue(sessions.getOrCreate(origin).runtimePairCount() <= 6)
    }
}
