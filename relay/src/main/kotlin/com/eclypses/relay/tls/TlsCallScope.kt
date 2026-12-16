package com.eclypses.relay.tls

/**
 * Collects the [HandshakeRecord] of the socket a synchronous call opened on this thread. A call that
 * reused a pooled connection opens none, so its scope stays empty and its failure is never a refusal.
 */
internal object TlsCallScope {

    class Scope internal constructor(val startNanos: Long, internal val previous: Scope?) {
        @Volatile
        var record: HandshakeRecord? = null
            internal set
    }

    private val current = ThreadLocal<Scope?>()

    /** OkHttp 4 connects on the calling thread; OkHttp 5 fast fallback connects on its own threads. */
    val connectsOnCallThread: Boolean by lazy { (okHttpMajorVersion() ?: 4) < 5 }

    fun begin(): Scope = Scope(System.nanoTime(), current.get()).also { current.set(it) }

    fun end(scope: Scope) {
        if (current.get() === scope) current.set(scope.previous)
    }

    fun note(record: HandshakeRecord) {
        current.get()?.record = record
    }

    /** The scope's record, or under OkHttp 5 the factory's newest one for the endpoint since the call began. */
    fun recordFor(scope: Scope, factory: RecordingSocketFactory, host: String, port: Int): HandshakeRecord? =
        scope.record ?: if (connectsOnCallThread) null else factory.lastRecord(host, port, scope.startNanos)

    private fun okHttpMajorVersion(): Int? = runCatching {
        val version = Class.forName("okhttp3.OkHttp").getField("VERSION").get(null) as String
        version.substringBefore('.').toInt()
    }.getOrNull()
}
