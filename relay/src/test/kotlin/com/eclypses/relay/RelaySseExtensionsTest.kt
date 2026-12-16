package com.eclypses.relay

import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

/** R6: `openEventStream` hands the kinds with no reply to its `onFailure`, or to `onError` with -1 by default. */
class RelaySseExtensionsTest {
    private val refused = RelayClientCertificateException(
        RelayClientCertificateException.HANDSHAKE_REFUSED, -1, "", "handshake_refused: test", IOException("alert"),
    )

    private class Errors {
        val seen = ArrayList<Triple<String, Int, String>>()
        val onError: (String, Int, String, Map<String, List<String>>?) -> Unit = { id, status, message, headers ->
            assertEquals(null, headers)
            seen += Triple(id, status, message)
        }
    }

    private fun listener(errors: Errors, onFailure: (String, Throwable) -> Unit) =
        eventStreamListener({ _, _, _ -> }, { _, _ -> }, {}, {}, errors.onError, onFailure)

    @Test
    fun `an onFailure argument receives the typed cause and onError stays quiet`() {
        val errors = Errors()
        val failures = ArrayList<Pair<String, Throwable>>()
        listener(errors) { id, cause -> failures += id to cause }.onFailure("s1", refused)
        assertEquals("s1", failures.single().first)
        assertSame(refused, failures.single().second)
        assertTrue(errors.seen.isEmpty())
    }

    @Test
    fun `without one the failure reaches onError with status -1 and the cause's message`() {
        val errors = Errors()
        listener(errors, failureAsError(errors.onError)).onFailure("s2", refused)
        assertEquals(Triple("s2", -1, "handshake_refused: test"), errors.seen.single())
        listener(errors, failureAsError(errors.onError)).onFailure("s3", IOException())
        assertEquals(Triple("s3", -1, ""), errors.seen.last())
    }

    @Test
    fun `the other callbacks still reach their own lambdas`() {
        val events = ArrayList<String>()
        val built = eventStreamListener(
            { id, status, _ -> events += "opened $id $status" },
            { id, data -> events += "data $id ${String(data)}" },
            { id -> events += "completed $id" },
            { id -> events += "cancelled $id" },
            { id, status, message, _ -> events += "error $id $status $message" },
            { id, _ -> events += "failure $id" },
        )
        built.onOpened("a", 200, emptyMap())
        built.onData("a", "x".toByteArray())
        built.onCompleted("a")
        built.onCancelled("b")
        built.onError("c", 484, "client_cert_required: no", null)
        built.onFailure("d", refused)
        assertEquals(
            listOf("opened a 200", "data a x", "completed a", "cancelled b", "error c 484 client_cert_required: no", "failure d"),
            events,
        )
    }
}
