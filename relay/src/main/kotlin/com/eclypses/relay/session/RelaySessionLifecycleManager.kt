package com.eclypses.relay.session

import com.eclypses.mte.wire.PairId
import com.eclypses.mte.wire.RelayAction
import com.eclypses.mte.wire.Token
import com.eclypses.relay.LogHelper
import com.eclypses.relay.RelayClientSettings
import com.eclypses.relay.RelayWarnings
import com.eclypses.relay.persistence.RelayStateStore
import com.eclypses.relay.transport.RelayTlsErrors
import java.nio.charset.StandardCharsets
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit

/**
 * Every method takes the session's current routing token so the call can echo it in
 * `X-MTE-Relay-Route`, which is what pins a client to one relay replica. Null means the
 * server never minted one and the header is omitted.
 */
interface RelayControlPlaneClient {
    /**
     * @param existingToken the token to refresh, or null for a first authentication.
     *   The relay answers a token it refuses -- invalid or past `tokenMaxAgeSeconds` --
     *   with a *new* client id rather than an error, so a caller that presented one must
     *   compare the client id that comes back before assuming its pairs are still live.
     */
    fun authenticate(origin: String, existingToken: com.eclypses.mte.wire.Token?): RelayAuthResponse

    /**
     * @param sequenceWindow decoder sequence window, from discovery.
     * @param timeWindow decoder time window, from discovery. Both are pairing inputs
     *   rather than hints: each end builds its decoder from them, so a disagreement is
     *   no pair at all rather than a degraded one, and nothing in the failure says why.
     */
    fun pair(
        origin: String,
        token: com.eclypses.mte.wire.Token,
        pairPoolSize: Int,
        sequenceWindow: Int,
        timeWindow: Long,
    ): RelayPairingResult

    /**
     * Refreshes every pair the client holds and deletes those in [drop]. One call, not
     * one per pair: the relay does the whole client in a single store operation.
     */
    fun keepAlive(origin: String, token: com.eclypses.mte.wire.Token, drop: List<com.eclypses.mte.wire.PairId>)
}

/**
 * Phase 2 lifecycle coordinator for auth/pair readiness and deterministic repair flow.
 */
class RelaySessionLifecycleManager(
    private val sessionManager: RelaySessionManager,
    internal val controlPlaneClient: RelayControlPlaneClient,
    private val stateStore: RelayStateStore? = null,
    private val keepAliveScheduler: ScheduledExecutorService = defaultKeepAliveScheduler(),
    /**
     * Milliseconds on a clock that keeps counting while the device sleeps.
     *
     * `System.nanoTime` stops in deep sleep, so a phone that slept through the relay's session
     * timeout looked, by it, as if no time had passed.
     */
    private val elapsedRealtimeMillis: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    /** Unix seconds, for reading a token's issued-at. */
    private val wallClockSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
    /** The session's encode type, needed to check it against what the relay accepts. */
    private val useMke: Boolean = true,
    /** Whether cookies ride relay calls, so a relay that forwards them can say so is wasted. */
    private val cookiesEnabled: Boolean = true,
    /** SHA-256 hex of the client identity's leaf in force, or null when none is set or it is unknown. */
    private val identityKey: () -> String? = { null },
    /** Loads the client identity, throwing `RelayClientIdentityUnavailableException`; before any pair is leased. */
    internal val resolveIdentity: () -> Unit = {},
) {
    private val keepAliveTasks = ConcurrentHashMap<String, ScheduledFuture<*>>()

    /** Origins that refused this client's certificate: no keep-alive, refill or replacement until an answer. */
    private val stoppedOrigins = ConcurrentHashMap.newKeySet<String>()

    /** The identity key each origin's token was issued under, and the origins to repair for a new identity. */
    private val tokenIdentityKeys = ConcurrentHashMap<String, String>()
    private val identityRepairOrigins = ConcurrentHashMap.newKeySet<String>()
    /**
     * When the relay last refreshed every pair of a session: the pairing that made the pool,
     * or the last keep-alive it accepted. A request refreshes only its own pair.
     */
    private val poolRefreshedAtByOrigin = ConcurrentHashMap<String, Long>()
    private val keepAliveTelemetryByOrigin = ConcurrentHashMap<String, KeepAliveTelemetry>()
    private val settingsByOrigin = ConcurrentHashMap<String, RelayClientSettings>()

    /**
     * Origins whose settings the caller set deliberately, via [updateSettings].
     *
     * Discovery adopts a server-derived keepalive interval only where the caller expressed no
     * preference, so the two have to be told apart. [getSettings] cannot: it inserts defaults
     * on first read, after which every origin looks configured.
     */
    private val callerConfiguredOrigins = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun getSettings(origin: String): RelayClientSettings {
        return settingsByOrigin.computeIfAbsent(origin) { RelayClientSettings.defaults() }
    }

    fun updateSettings(origin: String, newSettings: RelayClientSettings) {
        settingsByOrigin[origin] = newSettings
        callerConfiguredOrigins += origin
        sessionManager.get(origin)?.let { session ->
            synchronized(session) {
                ensureKeepAliveLoop(session)
            }
        }
    }

    fun describeKeepAlive(origin: String): String {
        val session = sessionManager.get(origin)
        val telemetry = keepAliveTelemetryByOrigin[origin]
        if (session == null && telemetry == null) {
            val settings = getSettings(origin)
            return buildString {
                append("Origin: ").append(origin)
                append("\nSession: not initialized")
                append("\nConfigured keep-alive interval: ")
                    .append(settings.keepAliveIntervalSeconds)
                    .append("s")
                append("\nLoop active: false")
                append("\nMaintained pair ids: []")
            }
        }

        val state: RelaySessionState?
        val hasClientId: Boolean
        val pairIds: List<PairId>
        val settings = getSettings(origin)
        synchronized(session ?: return buildString {
            append("Origin: ").append(origin)
            append("\nSession: not initialized")
            append("\nConfigured keep-alive interval: ")
                .append(settings.keepAliveIntervalSeconds)
                .append("s")
            append("\nLoop active: ").append(telemetry?.loopActive == true)
            append("\nLast event: ").append(telemetry?.lastEvent ?: "none")
            append("\nMaintained pair ids: []")
        }) {
            state = session.state
            hasClientId = session.hasClientId()
            pairIds = session.currentRuntimePairIds()
        }

        return buildString {
            append("Origin: ").append(origin)
            append("\nSession state: ").append(state)
            append("\nClient id present: ").append(hasClientId)
            append("\nConfigured keep-alive interval: ")
                .append(settings.keepAliveIntervalSeconds)
                .append("s")
            append("\nLoop active: ").append(telemetry?.loopActive == true)
            append("\nMaintained pair count: ").append(pairIds.size)
            append("\nMaintained pair ids: ").append(pairIds)
            append("\nLast event: ").append(telemetry?.lastEvent ?: "none")
            append("\nLast scheduled: ").append(formatTelemetryTime(telemetry?.scheduledAtEpochMillis))
            append("\nLast attempt: ").append(formatTelemetryTime(telemetry?.lastAttemptAtEpochMillis))
            append("\nLast success: ").append(formatTelemetryTime(telemetry?.lastSuccessAtEpochMillis))
            append("\nLast loop progress age: ").append(formatElapsedAge(telemetry?.lastProgressAtElapsedMillis))
            append("\nLast failure: ").append(telemetry?.lastFailureMessage ?: "none")
        }
    }


    fun ensureReady(origin: String): RelaySessionSnapshot {
        val session = sessionManager.getOrCreate(origin)
        synchronized(session) {
            if (identityRepairOrigins.remove(origin)) {
                return repairForNewIdentity(session)
            }
            if (session.state == RelaySessionState.READY && session.hasClientId() && session.pairCount() > 0) {
                if (poolOutlivedRelaySession(session)) {
                    return renewStalePool(session)
                }
                refreshTokenIfAging(session)
                return session.snapshot()
            }
            if (session.state == RelaySessionState.FAILED) {
                session.transition(RelaySessionState.INITIALIZING)
            }

            return initializeSession(session)
        }
    }

    fun repair(origin: String): RelaySessionSnapshot {
        val session = sessionManager.getOrCreate(origin)
        synchronized(session) {
            stopKeepAliveLoop(origin)
            if (session.state == RelaySessionState.READY) {
                session.transition(RelaySessionState.REPAIRING)
            }
            return initializeSession(session, clearExistingState = true, mergeNewPairs = false)
        }
    }

    fun manualRepair(origin: String): RelaySessionSnapshot {
        val session = sessionManager.getOrCreate(origin)
        synchronized(session) {
            stopKeepAliveLoop(origin)
            when (session.state) {
                RelaySessionState.READY -> session.transition(RelaySessionState.REPAIRING)
                RelaySessionState.FAILED -> session.transition(RelaySessionState.INITIALIZING)
                else -> {}
            }
            // A re-pair replaces the pairs, not the client: the token is presented at auth
            // and the relay refreshes it, as iOS's re-pair does. Clearing the id first, as
            // this did, left every old pair on the relay with nothing able to name it in a
            // drop list. A token the relay refuses still gets a new id, and initializeSession
            // hands the old pairs back under the old one.
            session.discardIdlePairs()
            session.getToken()?.let { flushDropList(session, it) }
            return initializeSession(session, clearExistingState = false, mergeNewPairs = true)
        }
    }

    /**
     * Checks a pair out of the pool for one request, which has it to itself until it hands it
     * back with [releasePair].
     *
     * A pair's MTE state advances with every operation, so two requests must never share one.
     * Takes a free pair if there is one; otherwise pairs a new one, up to `maxPairs`; otherwise
     * waits up to `acquisitionWaitTime` for one to come free.
     *
     * @throws RelayPairCapacityExhaustedException when none came free in time.
     */
    fun acquirePair(origin: String): RelayRuntimePair {
        val session = sessionManager.getOrCreate(origin)
        val settings = getSettings(origin)
        val deadlineNanos = System.nanoTime() +
            (settings.acquisitionWaitTime * NANOS_PER_SECOND).toLong()
        var relayRefusedGrowth = false
        while (true) {
            val leased = session.leaseRuntimePairRoundRobin()
                ?: if (relayRefusedGrowth) {
                    null
                } else {
                    try {
                        pairOnDemand(session, settings.maxPairs)
                    } catch (failure: RelayControlPlaneException) {
                        if (failure.error.reason != "pair_limit") throw failure
                        // The registry's action: stop growing. The pairs already held still
                        // work, so wait for one rather than fail a request that can be served.
                        relayRefusedGrowth = true
                        null
                    }
                }
            if (leased != null) {
                refillIfLow(session, settings)
                return leased
            }
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0) {
                throw RelayPairCapacityExhaustedException(settings.maxPairs)
            }
            session.awaitPoolChange(TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1))
        }
    }

    /** Hands back a pair from [acquirePair]. A no-op if the pair was discarded meanwhile. */
    fun releasePair(origin: String, pairId: PairId) {
        sessionManager.get(origin)?.releaseLeasedRuntimePair(pairId)
    }

    /**
     * Pairs one more for the request asking, or returns null with no room or a replaced client.
     *
     * Outside the session's lock throughout: the slot is what keeps the pool within bounds, and
     * holding the lock would stall every other request behind this round trip.
     */
    private fun pairOnDemand(session: RelayOriginSession, maxPairs: Int): RelayRuntimePair? {
        if (session.reservePairSlots(maxPairs, 1) == 0) return null
        try {
            val token = session.getToken()
                ?: throw IllegalStateException("missing token for ${session.origin}")
            val result = pairFlushingOnLimit(session, token, 1)
            val pair = result.runtimePairs.single()
            synchronized(session) {
                // A repair that replaced the client id while this was on the wire orphans the
                // pair: it belongs to the old id, and the relay would answer 470 for it.
                if (session.getToken()?.clientIdHex != token.clientIdHex) return null
                session.addLeasedRuntimePair(result.materials.single(), pair)
            }
            persistPairIds(session)
            LogHelper.info(
                "RelaySessionLifecycleManager",
                "Paired 1 on demand for ${session.origin}; total pairs=${session.pairCount()}",
            )
            return pair
        } finally {
            session.releasePairSlots(1)
        }
    }

    /**
     * Tops the free pairs back up to `minPairs` in the background, so the next requests find one
     * ready instead of paying for a pairing themselves. Best effort: a refill that fails costs
     * nothing but that, and the next acquire tries again. None while the origin is stopped.
     */
    private fun refillIfLow(session: RelayOriginSession, settings: RelayClientSettings) {
        if (isStopped(session.origin)) return
        val shortfall = settings.minPairs - session.availableRuntimePairCount() -
            session.reservedPairSlotCount()
        if (shortfall <= 0) return
        val slots = session.reservePairSlots(settings.maxPairs, shortfall)
        if (slots == 0) return
        keepAliveScheduler.schedule({
            try {
                val token = session.getToken() ?: return@schedule
                val result = pairFlushingOnLimit(session, token, slots)
                synchronized(session) {
                    if (session.getToken()?.clientIdHex != token.clientIdHex) return@schedule
                    session.addPairMaterials(result.materials)
                    session.addRuntimePairs(result.runtimePairs)
                }
                persistPairIds(session)
            } catch (failure: Exception) {
                if (RelayTlsErrors.isStopKind(failure)) noteStopKind(session.origin)
                LogHelper.info(
                    "RelaySessionLifecycleManager",
                    "Could not refill pairs for ${session.origin}: ${failure.message}",
                )
            } finally {
                session.releasePairSlots(slots)
            }
        }, 0, TimeUnit.MILLISECONDS)
    }

    /** Records the current pairs, so the next launch can hand back ones this launch added. */
    private fun persistPairIds(session: RelayOriginSession) {
        val token = session.getToken() ?: return
        saveToken(session.origin, token, session.currentRuntimePairIds())
    }

    /**
     * Discards a pair without waiting on the relay; the replacement comes from the background
     * refill. For a request that failed or was cancelled: its caller must not sit through a
     * pairing round trip, least of all to a relay that has stopped answering. [refill] false
     * asks for no replacement, for a request the server refused at the TLS layer.
     */
    @JvmOverloads
    fun discardPair(origin: String, pairId: PairId, refill: Boolean = true) {
        val session = sessionManager.get(origin) ?: return
        if (!synchronized(session) { session.removePair(pairId) }) return
        persistPairIds(session)
        if (refill) refillIfLow(session, getSettings(origin))
    }

    /**
     * Puts [origin] in the stopped state after a client certificate refusal or an untrusted server:
     * its keep-alive loop ends, and no refill, replacement or repair runs until [noteRelayAnswered]
     * or a new identity. The app's own next call is still tried.
     */
    fun noteStopKind(origin: String) {
        // Under the session lock, so it cannot interleave with a noteRelayAnswered that restarts the loop.
        val session = sessionManager.get(origin)
        val added = if (session == null) stopOrigin(origin) else synchronized(session) { stopOrigin(origin) }
        if (added) {
            LogHelper.warn(
                "RelaySessionLifecycleManager",
                "$origin refused this client's certificate or is not trusted; stopping background traffic to it",
            )
        }
    }

    private fun stopOrigin(origin: String): Boolean {
        val added = stoppedOrigins.add(origin)
        stopKeepAliveLoop(origin)
        return added
    }

    /** A call to [origin] got an HTTP answer other than a 484 certificate refusal: leaves the stopped state. */
    fun noteRelayAnswered(origin: String) {
        if (!stoppedOrigins.contains(origin)) return
        val session = sessionManager.get(origin)
        if (session == null) {
            stoppedOrigins.remove(origin)
            return
        }
        synchronized(session) {
            if (!stoppedOrigins.remove(origin)) return
            if (session.state == RelaySessionState.READY) ensureKeepAliveLoop(session)
        }
    }

    fun isStopped(origin: String): Boolean = stoppedOrigins.contains(origin)

    /**
     * A new client identity is in force. Every origin whose token was issued under another identity,
     * or an unknown one, repairs before its next call or keep-alive, so the server never answers 475.
     */
    fun markIdentityChanged(newKey: String?) {
        stoppedOrigins.clear()
        for (snapshot in sessionManager.allSnapshots()) {
            val issuedUnder = tokenIdentityKeys[snapshot.origin]
            if (newKey == null || issuedUnder == null || issuedUnder != newKey) {
                identityRepairOrigins += snapshot.origin
            }
        }
    }

    /**
     * Drops the token and the pairs and authenticates and pairs again. The old pairs cannot be handed
     * back: the token naming them is bound to the previous identity, so they age out on the relay.
     */
    private fun repairForNewIdentity(session: RelayOriginSession): RelaySessionSnapshot {
        LogHelper.info(
            "RelaySessionLifecycleManager",
            "A new client identity is set; replacing the client id and pairs for ${session.origin}",
        )
        stopKeepAliveLoop(session.origin)
        removePersistedToken(session.origin)
        tokenIdentityKeys.remove(session.origin)
        session.clearControlPlaneState()
        if (session.state == RelaySessionState.READY) {
            session.transition(RelaySessionState.REPAIRING)
        } else if (session.state == RelaySessionState.FAILED) {
            session.transition(RelaySessionState.INITIALIZING)
        }
        return initializeSession(session)
    }

    fun discardAndReplacePair(origin: String, pairId: PairId): RelaySessionSnapshot {
        val session = sessionManager.getOrCreate(origin)
        synchronized(session) {
            if (!session.removePair(pairId)) {
                return session.snapshot()
            }

            val token = session.getToken()
                ?: throw IllegalStateException("missing token for $origin")
            try {
                val pairingResult = controlPlaneClient.pair(
                    session.origin,
                    token,
                    1,
                    session.sequenceWindow(),
                    session.timeWindow(),
                )
                session.addPairMaterials(pairingResult.materials)
                session.addRuntimePairs(pairingResult.runtimePairs)
                ensureKeepAliveLoop(session)
                LogHelper.info(
                    "RelaySessionLifecycleManager",
                    "Replaced 1 pair for ${session.origin}; total pairs=${session.pairCount()}",
                )
                if (session.state == RelaySessionState.FAILED) {
                    session.transition(RelaySessionState.INITIALIZING)
                    return initializeSession(session)
                }
                return session.snapshot()
            } catch (failure: Throwable) {
                // A refused certificate is not repaired by authenticating again.
                if (RelayTlsErrors.isStopKind(failure)) throw failure
                session.transition(RelaySessionState.REPAIRING)
                return initializeSession(session)
            }
        }
    }

    private fun initializeSession(
        session: RelayOriginSession,
        clearExistingState: Boolean,
        mergeNewPairs: Boolean,
    ): RelaySessionSnapshot {
        try {
            if (clearExistingState) {
                session.clearControlPlaneState()
            }
            val settings = getSettings(session.origin)
            loadPersistedToken(session)
            val presented = session.getToken()
            // Read before the auth: a rotation during it must not be recorded as the key this token was issued under.
            val key = identityKey()
            val authResponse = controlPlaneClient.authenticate(session.origin, presented)
            noteTokenIdentity(session.origin, key)

            // A token the relay refuses -- malformed, or past tokenMaxAgeSeconds -- is not
            // an error: it answers with a NEW client id and says nothing. Every pair this
            // session holds belongs to the old id and is now orphaned, so keeping them
            // would mean a pool whose every member answers 470 pair_not_found. Compare and
            // drop rather than assume the refresh was in place.
            if (presented != null && presented.clientIdHex != authResponse.token.clientIdHex) {
                LogHelper.info(
                    "RelaySessionLifecycleManager",
                    "Relay ${session.origin} issued a new client id at auth; the previous " +
                        "token was invalid or aged, so its pairs are discarded.",
                )
                // Named under the id that owns them, and before it is replaced. The drop list
                // is addressed by client id: after this the new id cannot refer to them, and
                // they would sit on the relay until they age out.
                handBackEveryPair(session, presented)
                session.clearControlPlaneState()
            }

            // Checked before pairing so an incompatible relay reports why rather than
            // surfacing as a generic pairing failure on the first frame.
            applyDiscovery(session, authResponse.discovery)
            session.setToken(authResponse.token)
            val pairingResult = pairFlushingOnLimit(session, authResponse.token, settings.basePairs)
            if (mergeNewPairs) {
                session.addPairMaterials(pairingResult.materials)
                session.addRuntimePairs(pairingResult.runtimePairs)
            } else {
                session.setPairMaterials(pairingResult.materials)
                session.setRuntimePairs(pairingResult.runtimePairs)
            }
            // After the pairs exist, so the record names what this launch actually holds.
            saveToken(session.origin, authResponse.token, session.currentRuntimePairIds())
            LogHelper.info(
                "RelaySessionLifecycleManager",
                "Created ${pairingResult.runtimePairs.size} pairs for ${session.origin}; total pairs=${session.pairCount()}",
            )
            poolRefreshedAtByOrigin[session.origin] = elapsedRealtimeMillis()
            // The relay answered auth and pair, so the origin is no longer stopped.
            stoppedOrigins.remove(session.origin)
            ensureKeepAliveLoop(session)
            if (session.state == RelaySessionState.INITIALIZING) {
                session.transition(RelaySessionState.READY)
            } else if (session.state == RelaySessionState.REPAIRING) {
                session.transition(RelaySessionState.READY)
            }
            return session.snapshot()
        } catch (failure: Throwable) {
            session.transition(RelaySessionState.FAILED)
            throw failure
        }
    }

    private fun initializeSession(session: RelayOriginSession): RelaySessionSnapshot {
        return initializeSession(session, clearExistingState = false, mergeNewPairs = false)
    }

    private fun noteTokenIdentity(origin: String, key: String?) {
        if (key == null) tokenIdentityKeys.remove(origin) else tokenIdentityKeys[origin] = key
    }

    /**
     * Adopts what the relay reported about itself, failing the session only for the three
     * conditions that would otherwise surface as an unexplained pairing error.
     */
    private fun applyDiscovery(session: RelayOriginSession, discovery: com.eclypses.mte.wire.Discovery) {
        session.setDiscovery(discovery)

        RelayDiscoveryChecks.assertCompatible(
            origin = session.origin,
            discovery = discovery,
            clientProfile = MteProfileSource.profile,
            clientKyberStrength = MtePairDraft.KYBER_STRENGTH,
        ).forEach { if (session.shouldWarn(it.key)) warn(it.message) }

        val wanted = if (useMke) com.eclypses.mte.wire.MteType.MKE else com.eclypses.mte.wire.MteType.MTE
        if (!RelayDiscoveryChecks.accepts(discovery, wanted)) {
            throw RelayIncompatibleException(
                "Relay ${session.origin} does not accept $wanted; it bounds metadata for " +
                    "${discovery.maxMetadataBytes.keys}.",
            )
        }

        LogHelper.debug(
            "RelaySessionLifecycleManager",
            "Relay ${session.origin} reports buildVersion=${discovery.buildVersion}, " +
                "frameVersions=${discovery.frameVersions}, features=${discovery.features}, " +
                "sequenceWindow=${discovery.sequenceWindow}, timeWindow=${discovery.timeWindow}",
        )

        applyTuning(session, discovery)

        // A relay that forwards cookies to the origin cannot do so for a client that sends
        // none, and the symptom is an origin that behaves as though the caller is never
        // logged in — far from the switch that caused it.
        val forwardsCookies = (discovery.raw["forwardBrowserCookies"] as? com.eclypses.mte.wire.JsonBool)?.value
        if (forwardsCookies == true &&
            !cookiesEnabled &&
            session.shouldWarn("cookies-disabled-but-forwarded")
        ) {
            warn(
                "Cookies are disabled on this client, but ${session.origin} forwards them to " +
                    "the origin. No cookie will ever reach it, so anything the origin " +
                    "authenticates with a cookie will behave as though nobody is signed in.",
            )
        }
    }

    /**
     * Adopts the pool and keepalive values the relay reports, where the caller expressed no
     * preference of their own. Nothing here fails a session — a client that ignored all of it
     * still works, just less well matched to the server it is talking to.
     */
    private fun applyTuning(session: RelayOriginSession, discovery: com.eclypses.mte.wire.Discovery) {
        val origin = session.origin
        val current = getSettings(origin)
        var next = current

        val timeoutSeconds = (discovery.raw["sessionTimeoutSeconds"] as? com.eclypses.mte.wire.JsonNumber)
            ?.raw?.toIntOrNull()?.takeIf { it > 0 }
        if (timeoutSeconds != null) {
            // A third of the server's idle timeout, so a pair is touched twice before it can
            // expire. Clamped to the range the settings type allows.
            val third = timeoutSeconds / 3
            val derived = third.coerceIn(MIN_KEEP_ALIVE_SECONDS, MAX_KEEP_ALIVE_SECONDS)
            if (!callerConfiguredOrigins.contains(origin)) {
                if (derived != current.keepAliveIntervalSeconds) {
                    next = next.buildUpon().setKeepAliveIntervalSeconds(derived).build()
                    LogHelper.debug(
                        "RelaySessionLifecycleManager",
                        "Keep-alive interval for $origin derived from the relay's " +
                            "${timeoutSeconds}s session timeout: ${derived}s",
                    )
                }
            } else if (current.keepAliveIntervalSeconds > third &&
                session.shouldWarn("keepalive-longer-than-timeout")
            ) {
                warn(
                    "Keep-alive interval for $origin is ${current.keepAliveIntervalSeconds}s but " +
                        "the relay's session timeout is ${timeoutSeconds}s, so pairs can expire " +
                        "between keep-alives. Use ${third}s or less.",
                )
            }
            if (third < MIN_KEEP_ALIVE_SECONDS && session.shouldWarn("relay-timeout-too-short")) {
                warn(
                    "The relay's session timeout for $origin is ${timeoutSeconds}s. A third of " +
                        "that is below the ${MIN_KEEP_ALIVE_SECONDS}s minimum keep-alive " +
                        "interval, so pairs may expire between keep-alives.",
                )
            }
        }

        val cap = discovery.maxPairsPerClient
        if (cap != null && (next.maxPairs > cap || next.basePairs > cap || next.minPairs > cap)) {
            next = next.buildUpon()
                .setMinPairs(minOf(next.minPairs, cap))
                .setBasePairs(minOf(next.basePairs, cap))
                .setMaxPairs(minOf(next.maxPairs, cap))
                .build()
            if (session.shouldWarn("max-pairs-clamped")) {
                warn("Relay $origin allows at most $cap pairs per client; pool sizes were clamped.")
            }
        }

        if (next != current) {
            settingsByOrigin[origin] = next
        }
    }

    private fun warn(message: String) {
        if (RelayWarnings.enabled) {
            LogHelper.warn("RelaySessionLifecycleManager", message)
        }
    }

    /**
     * Restores the token from the last run, so a restart refreshes an identity rather
     * than taking a new one and stranding whatever pairs the relay still holds.
     *
     * A stored value that no longer parses is dropped rather than raised: the token
     * format is part of the wire, so an upgrade across a format change finds one, and
     * the right answer is a fresh authentication, not a failed start.
     */
    private fun loadPersistedToken(session: RelayOriginSession) {
        if (session.hasClientId()) {
            return
        }
        val persisted = runCatching { stateStore?.load(session.origin) }
            .getOrNull()
            ?.toString(StandardCharsets.UTF_8)
            ?.takeIf { it.isNotBlank() }
            ?: return
        val lines = persisted.lineSequence().toList()
        val orphaned = lines.getOrNull(1)
            ?.split(',')
            ?.mapNotNull { id -> runCatching { PairId.parse(id.trim()) }.getOrNull() }
            .orEmpty()
        runCatching { Token.parse(lines.first().trim()) }
            .onSuccess {
                session.setToken(it)
                if (orphaned.isNotEmpty()) {
                    // No session entry and no MTE state -- only a debt to settle.
                    LogHelper.info(
                        "RelaySessionLifecycleManager",
                        "Inheriting ${orphaned.size} pairs from a previous session of ${session.origin} to hand back",
                    )
                    session.oweDrops(orphaned)
                }
            }
            .onFailure {
                LogHelper.debug(
                    "RelaySessionLifecycleManager",
                    "Discarding an unreadable stored token for ${session.origin}: ${it.message}",
                )
                removePersistedToken(session.origin)
            }
    }

    /**
     * Stores the token and the pair ids it owns.
     *
     * Frame v2 keeps the client id across launches -- it is the route header for the client's
     * life -- and every launch pairs a fresh pool. Without the ids the previous launch's pairs
     * are unnameable and sit on the relay until they age out, counting against
     * `maxPairsPerClient` the whole time: roughly forty launches to 490 `pair_limit`, measured.
     *
     * Line one is the token, line two the ids. A record written before this has no second
     * line and still reads, which costs nothing and avoids stranding an identity over a
     * format change. The ids are not secret -- a pair id travels in the clear in the drop
     * list -- and no MTE state is kept: they exist only to be deleted.
     */
    /**
     * Discards every pair and tells the relay so, in one keep-alive, now.
     *
     * For the paths that abandon a whole pool. Those cannot wait for the next tick: they are
     * about to clear or replace the client id, and the drop list is addressed by it.
     */
    private fun handBackEveryPair(session: RelayOriginSession, token: Token?) {
        val owed = synchronized(session) {
            session.discardAllPairs()
            session.pendingDropIds(maxPairsPerClient(session))
        }
        val presented = token ?: session.getToken() ?: return
        if (owed.isEmpty()) return
        runCatching { controlPlaneClient.keepAlive(session.origin, presented, owed) }
            .onSuccess { synchronized(session) { session.acknowledgeDrops(owed) } }
            .onFailure {
                LogHelper.info(
                    "RelaySessionLifecycleManager",
                    "${session.origin} did not accept the drop list; ${owed.size} pairs will age out instead",
                )
            }
    }

    /**
     * Pairs, and settles the drop list once if the relay says the ceiling is in the way.
     *
     * The registry's action for 490 `pair_limit` is to flush dropped pairs through keep-alive
     * and retry once, then stop growing. Keyed on the reason and not the status: 490
     * `profile_mismatch` is a library build disagreement that no retry fixes.
     *
     * Once, then stop. A second refusal means the ceiling is real rather than this client's
     * unreturned pairs, and retrying would only add to it.
     */
    private fun pairFlushingOnLimit(
        session: RelayOriginSession,
        token: Token,
        count: Int,
    ): RelayPairingResult {
        return try {
            controlPlaneClient.pair(
                session.origin,
                token,
                count,
                session.sequenceWindow(),
                session.timeWindow(),
            )
        } catch (failure: RelayControlPlaneException) {
            if (failure.error.reason != "pair_limit") {
                throw failure
            }
            LogHelper.info(
                "RelaySessionLifecycleManager",
                "${session.origin} refused pairing with 490 pair_limit; flushing the drop list and retrying once",
            )
            flushDropList(session, token)
            controlPlaneClient.pair(
                session.origin,
                token,
                count,
                session.sequenceWindow(),
                session.timeWindow(),
            )
        }
    }

    /**
     * Sends whatever is owed now, rather than waiting for the next keep-alive tick.
     *
     * Best effort: a relay that refuses leaves the pairs to age out, which is no worse than
     * the caller was already facing. A refused certificate stops the origin and is rethrown.
     */
    private fun flushDropList(session: RelayOriginSession, token: Token) {
        val drop = synchronized(session) { session.pendingDropIds(maxPairsPerClient(session)) }
        if (drop.isEmpty()) {
            LogHelper.info(
                "RelaySessionLifecycleManager",
                "Nothing owed to flush for ${session.origin}; the ceiling is not this client's unreturned pairs",
            )
            return
        }
        runCatching { controlPlaneClient.keepAlive(session.origin, token, drop) }
            .onSuccess { synchronized(session) { session.acknowledgeDrops(drop) } }
            .onFailure {
                // A refused certificate ends the repair here instead of authenticating into a second refusal.
                if (RelayTlsErrors.isStopKind(it)) {
                    noteStopKind(session.origin)
                    throw it
                }
                LogHelper.info(
                    "RelaySessionLifecycleManager",
                    "${session.origin} did not accept the drop list; ${drop.size} pairs will age out instead",
                )
            }
    }

    /**
     * What the relay accepts in one drop list, and the ceiling this client spends against.
     *
     * Falls back to the section 11 default when discovery has not been adopted yet, which is
     * only before the first auth.
     */
    private fun maxPairsPerClient(session: RelayOriginSession): Int {
        return session.getDiscovery()?.maxPairsPerClient ?: 200
    }

    private fun saveToken(origin: String, token: Token, pairIds: Collection<PairId> = emptyList()) {
        runCatching {
            val record = buildString {
                append(token.text)
                if (pairIds.isNotEmpty()) {
                    append('\n')
                    append(pairIds.joinToString(",") { it.text })
                }
            }
            stateStore?.save(origin, record.toByteArray(StandardCharsets.UTF_8))
        }
    }

    private fun removePersistedToken(origin: String) {
        runCatching {
            stateStore?.remove(origin)
        }
    }

    private fun ensureKeepAliveLoop(session: RelayOriginSession) {
        if (isStopped(session.origin)) {
            stopKeepAliveLoop(session.origin)
            return
        }
        if (session.getToken() == null || session.pairCount() == 0) {
            stopKeepAliveLoop(session.origin)
            return
        }

        val settings = getSettings(session.origin)
        val intervalSeconds = settings.keepAliveIntervalSeconds.toLong()
        val pairIds = session.currentRuntimePairIds()
        keepAliveTasks.remove(session.origin)?.cancel(false)
        keepAliveTasks[session.origin] = keepAliveScheduler.scheduleAtFixedRate(
            { runKeepAliveTick(session.origin) },
            intervalSeconds,
            intervalSeconds,
            TimeUnit.SECONDS,
        )
        val telemetry = keepAliveTelemetry(session.origin)
        telemetry.intervalSeconds = intervalSeconds
        telemetry.loopActive = true
        telemetry.scheduledAtEpochMillis = System.currentTimeMillis()
        telemetry.lastProgressAtElapsedMillis = elapsedRealtimeMillis()
        telemetry.lastEvent = "scheduled"
        LogHelper.info(
            "RelaySessionLifecycleManager",
            "Scheduled keep-alive for ${session.origin} every ${intervalSeconds}s with ${pairIds.size} maintained pairs: $pairIds",
        )
    }

    private fun stopKeepAliveLoop(origin: String) {
        val removed = keepAliveTasks.remove(origin)
        removed?.cancel(false)
        if (removed != null) {
            val telemetry = keepAliveTelemetry(origin)
            telemetry.loopActive = false
            telemetry.lastEvent = "stopped"
            LogHelper.info(
                "RelaySessionLifecycleManager",
                "Stopped keep-alive loop for $origin",
            )
        }
    }

    private fun runKeepAliveTick(origin: String) {
        val session = sessionManager.get(origin) ?: return
        val token: Token?
        val pairIds: List<PairId>
        val drop: List<PairId>
        synchronized(session) {
            if (session.state != RelaySessionState.READY || isStopped(origin)) {
                return
            }
            // A keep-alive under the old token from a new identity would draw 475, so repair instead.
            if (identityRepairOrigins.remove(origin)) {
                runCatching { repairForNewIdentity(session) }.onFailure {
                    if (RelayTlsErrors.isStopKind(it)) noteStopKind(origin)
                    LogHelper.warn(
                        "RelaySessionLifecycleManager",
                        "Could not repair $origin for the new client identity: ${it.message}",
                    )
                }
                return
            }
            // A tick that fires after the device slept through the relay's session timeout
            // must not count as a refresh: the relay has reaped these pairs, and a keep-alive
            // it accepts would only hide that until each pair failed a request.
            if (poolOutlivedRelaySession(session)) {
                runCatching { renewStalePool(session) }.onFailure {
                    LogHelper.warn(
                        "RelaySessionLifecycleManager",
                        "Could not renew the pool for $origin after the relay's session timeout: ${it.message}",
                    )
                }
                return
            }
            try {
                refreshTokenIfAging(session)
            } catch (failure: Throwable) {
                if (RelayTlsErrors.isStopKind(failure)) return
                throw failure
            }
            token = session.getToken()
            pairIds = session.currentRuntimePairIds()
            // Capped at what the relay accepts in one body; the remainder goes next tick.
            drop = session.pendingDropIds(maxPairsPerClient(session))
        }
        // A client that discarded its last pair still owes the relay the drop, so an empty
        // pool is not on its own a reason to skip.
        if (token == null || (pairIds.isEmpty() && drop.isEmpty())) {
            LogHelper.info(
                "RelaySessionLifecycleManager",
                "Skipping keep-alive for $origin because the token or the pairs are unavailable",
            )
            return
        }

        try {
            val telemetry = keepAliveTelemetry(origin)
            telemetry.lastAttemptAtEpochMillis = System.currentTimeMillis()
            telemetry.lastProgressAtElapsedMillis = elapsedRealtimeMillis()
            telemetry.lastEvent = "attempting"
            LogHelper.info(
                "RelaySessionLifecycleManager",
                "Sending keep-alive for $origin with ${pairIds.size} maintained pairs " +
                    "and ${drop.size} to drop: $pairIds",
            )
            // One call refreshes every pair this client holds and deletes the ones named.
            // The relay does not prune a live client's pairs on its own, so a discard this
            // client made is only real once it has been named here.
            controlPlaneClient.keepAlive(origin, token, drop)
            // Only what was sent. A discard made while this call was in flight is still owed,
            // and clearing the whole list would lose it with nothing left to name it.
            synchronized(session) { session.acknowledgeDrops(drop) }
            poolRefreshedAtByOrigin[origin] = elapsedRealtimeMillis()
            telemetry.lastSuccessAtEpochMillis = System.currentTimeMillis()
            telemetry.lastFailureMessage = null
            telemetry.lastEvent = "success"
        } catch (failure: Throwable) {
            val telemetry = keepAliveTelemetry(origin)
            telemetry.lastFailureMessage = failure.message ?: failure.javaClass.simpleName
            telemetry.lastEvent = "failed"
            // Keyed on the registry action, not on a status, and certainly not on a
            // substring of an exception message -- which is what this was. Five codes
            // carry reasons with opposite actions, so the status alone cannot decide.
            if (RelayTlsErrors.isStopKind(failure)) {
                noteStopKind(origin)
                return
            }
            val action = (failure as? RelayControlPlaneException)?.error?.action
            if (action == RelayAction.FULL_REPAIR) {
                invalidateKeepAlivePool(origin, "invalidated after ${failure.error.code} ${failure.error.reason}")
                return
            }
            LogHelper.warn(
                "RelaySessionLifecycleManager",
                "Keep-alive failed for $origin: ${failure.message}",
            )
        }
    }

    private fun invalidateKeepAlivePool(origin: String, reason: String) {
        stopKeepAliveLoop(origin)
        val session = sessionManager.get(origin) ?: return
        synchronized(session) {
            session.clearIdleControlPlaneStatePreservingLeasedPairs()
            removePersistedToken(origin)
            if (session.state == RelaySessionState.READY) {
                session.transition(RelaySessionState.REPAIRING)
            }
            session.transition(RelaySessionState.FAILED)
        }
        val telemetry = keepAliveTelemetry(origin)
        telemetry.loopActive = false
        telemetry.lastEvent = reason
        LogHelper.info(
            "RelaySessionLifecycleManager",
            "Keep-alive invalidated pooled pairs for $origin ($reason); next request will re-pair",
        )
    }

    private fun keepAliveTelemetry(origin: String): KeepAliveTelemetry {
        return keepAliveTelemetryByOrigin.computeIfAbsent(origin) { KeepAliveTelemetry() }
    }

    /**
     * Whether the relay can have reaped this pool: longer than its `sessionTimeoutSeconds` has
     * passed since anything refreshed every pair.
     *
     * Keep-alives run at a third of that timeout, so while the app runs this never trips. It
     * trips when the process was frozen or the device slept long enough for the relay to expire
     * the pairs, and every pair would otherwise fail its next request with 470.
     */
    private fun poolOutlivedRelaySession(session: RelayOriginSession): Boolean {
        val timeoutSeconds = sessionTimeoutSeconds(session) ?: return false
        val refreshedAt = poolRefreshedAtByOrigin[session.origin] ?: return false
        return elapsedRealtimeMillis() - refreshedAt > timeoutSeconds * MILLIS_PER_SECOND
    }

    private fun sessionTimeoutSeconds(session: RelayOriginSession): Long? =
        (session.getDiscovery()?.raw?.get("sessionTimeoutSeconds") as? com.eclypses.mte.wire.JsonNumber)
            ?.raw?.toLongOrNull()?.takeIf { it > 0 }

    /**
     * Replaces a pool the relay has expired, keeping the client id.
     *
     * The idle pairs are handed back rather than abandoned: if the relay has not reaped them
     * yet, the drop list frees them now, and if it has, naming them costs nothing. The token
     * is presented again at auth, so the client id survives unless the token itself aged out,
     * which [initializeSession] already handles. A pair a request holds stays with that request.
     */
    private fun renewStalePool(session: RelayOriginSession): RelaySessionSnapshot {
        LogHelper.info(
            "RelaySessionLifecycleManager",
            "No refresh reached ${session.origin} within its session timeout; replacing the pool",
        )
        stopKeepAliveLoop(session.origin)
        poolRefreshedAtByOrigin.remove(session.origin)
        session.discardIdlePairs()
        session.getToken()?.let { flushDropList(session, it) }
        session.transition(RelaySessionState.REPAIRING)
        return initializeSession(session, clearExistingState = false, mergeNewPairs = true)
    }

    /**
     * Section 10: refresh the token before `tokenMaxAgeSeconds` by calling auth with it.
     *
     * Max age is checked at pairing and keep-alive, not on requests, so a token that ages out
     * breaks the next keep-alive and every pairing after it. The relay answers a refresh with
     * the same client id and a new issued-at, and the pool carries on untouched.
     *
     * Best effort: a failed refresh is tried again on the next tick or request, and the token
     * is still good until it reaches its max age. A refused certificate stops the origin and is
     * rethrown, so the call or tick that asked sends nothing more.
     */
    private fun refreshTokenIfAging(session: RelayOriginSession) {
        val token = session.getToken() ?: return
        val maxAge = session.getDiscovery()?.tokenMaxAgeSeconds?.takeIf { it > 0 } ?: return
        if (!token.needsRefresh(maxAge, wallClockSeconds())) return
        val key = identityKey()
        val response = try {
            controlPlaneClient.authenticate(session.origin, token).also { noteTokenIdentity(session.origin, key) }
        } catch (failure: Throwable) {
            // A refused certificate fails the call or ends the tick now, so no second refused handshake follows.
            if (RelayTlsErrors.isStopKind(failure)) {
                noteStopKind(session.origin)
                throw failure
            }
            LogHelper.warn(
                "RelaySessionLifecycleManager",
                "Token refresh for ${session.origin} failed; will retry: ${failure.message}",
            )
            return
        }
        if (response.token.clientIdHex != token.clientIdHex) {
            // The relay would not refresh it (aged out, or a new domain secret) and issued a
            // new client id. The pool belongs to the old one, so it is handed back under that
            // id and replaced -- the same as initializeSession does on this answer.
            LogHelper.info(
                "RelaySessionLifecycleManager",
                "Relay ${session.origin} issued a new client id on refresh; replacing the pool",
            )
            stopKeepAliveLoop(session.origin)
            handBackEveryPair(session, token)
            session.clearControlPlaneState()
            removePersistedToken(session.origin)
            session.transition(RelaySessionState.REPAIRING)
            initializeSession(session)
            return
        }
        runCatching { applyDiscovery(session, response.discovery) }.onFailure {
            LogHelper.warn(
                "RelaySessionLifecycleManager",
                "Relay ${session.origin} changed its configuration incompatibly: ${it.message}",
            )
        }
        session.setToken(response.token)
        saveToken(session.origin, response.token, session.currentRuntimePairIds())
        LogHelper.info("RelaySessionLifecycleManager", "Refreshed the token for ${session.origin}")
    }

    private fun formatTelemetryTime(value: Long?): String {
        return if (value == null) "never" else Date(value).toString()
    }

    private fun formatElapsedAge(value: Long?): String {
        if (value == null) {
            return "unknown"
        }
        val ageMillis = (elapsedRealtimeMillis() - value).coerceAtLeast(0)
        return "${ageMillis}ms"
    }

    private data class KeepAliveTelemetry(
        var intervalSeconds: Long? = null,
        var loopActive: Boolean = false,
        var scheduledAtEpochMillis: Long? = null,
        var lastAttemptAtEpochMillis: Long? = null,
        var lastSuccessAtEpochMillis: Long? = null,
        var lastProgressAtElapsedMillis: Long? = null,
        var lastFailureMessage: String? = null,
        var lastEvent: String = "none",
    )

    companion object {
        private const val MILLIS_PER_SECOND = 1000L
        private const val NANOS_PER_SECOND = 1_000_000_000.0

        /** The names the relay uses for the two encode types in its `encodeTypes` list. */
        /** The range RelayClientSettings accepts for a keepalive interval. */
        private const val MIN_KEEP_ALIVE_SECONDS = 60
        private const val MAX_KEEP_ALIVE_SECONDS = 600

        private const val ENCODE_TYPE_MKE = "MKE"
        private const val ENCODE_TYPE_MTE = "MTE"

        private fun defaultKeepAliveScheduler(): ScheduledExecutorService {
            return Executors.newSingleThreadScheduledExecutor(
                ThreadFactory { runnable ->
                    Thread(runnable, "relay-keepalive").apply { isDaemon = true }
                },
            )
        }
    }
}
