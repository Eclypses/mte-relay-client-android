package com.eclypses.relay.session

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class MteLicenseSourceTest {

    @Test
    fun `no manifest entries uses the built-in licence`() {
        assertEquals(MteLicense.Source.BuiltIn, MteLicense.sourceFrom(null, null))
        assertEquals(MteLicense.Source.BuiltIn, MteLicense.sourceFrom("  ", ""))
    }

    @Test
    fun `both manifest entries are the app's licence`() {
        assertEquals(
            MteLicense.Source.AppConfiguration("Acme Corp", "abc123"),
            MteLicense.sourceFrom(" Acme Corp ", "abc123\n"),
        )
    }

    @Test
    fun `a numeric manifest value is read as text`() {
        // aapt turns <meta-data android:value="12345"> into an Int.
        assertEquals(MteLicense.Source.AppConfiguration("12345", "k"), MteLicense.sourceFrom(12345, "k"))
    }

    @Test
    fun `one entry without the other is an error, not a fallback`() {
        assertEquals(MteLicense.Source.Incomplete(MteLicense.KEY_META), MteLicense.sourceFrom("Acme Corp", null))
        assertEquals(MteLicense.Source.Incomplete(MteLicense.COMPANY_META), MteLicense.sourceFrom(null, "abc123"))
    }

    @Test
    fun `failure messages name the cause and the fix but never the key`() {
        val app = MteLicense.failureMessage(MteLicense.Source.AppConfiguration("Acme Corp", "secret-key"))
        assertTrue(app.contains("\"Acme Corp\""))
        assertFalse(app.contains("secret-key"))
        assertFalse(MteLicense.Source.AppConfiguration("Acme Corp", "secret-key").toString().contains("secret-key"))

        val builtIn = MteLicense.failureMessage(MteLicense.Source.BuiltIn)
        assertTrue(builtIn.contains(MteLicense.COMPANY_META))
        assertTrue(builtIn.contains("MteBase.initLicense"))

        assertTrue(MteLicense.failureMessage(MteLicense.Source.Incomplete(MteLicense.KEY_META)).contains("but not ${MteLicense.KEY_META}"))
    }
}
