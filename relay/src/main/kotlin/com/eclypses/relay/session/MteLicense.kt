package com.eclypses.relay.session

import android.content.Context
import android.content.pm.PackageManager
import com.eclypses.mte.MteBase
import com.eclypses.mte.MteMkeEnc
import com.eclypses.mte.MteStatus
import com.eclypses.relay.LogHelper
import com.eclypses.relay.RelayException
import com.eclypses.relay.RelaySettings

/**
 * The MTE licence, settled once for the process.
 *
 * Every path that touches MTE goes through [require], so a working codec is a property of the
 * library rather than of one entry point.
 *
 * **Why it probes first.** MTE's licence is process-wide, and a refused
 * `MteBase.initLicense` call un-licenses a library that an earlier call had licensed (verified
 * on the iOS simulator, same C core: good-then-bad leaves MTE unusable; bad-then-good works). An app on its own MTE
 * build may license it itself, and SocketX licenses the same library. So if MTE is already
 * usable this does not call `initLicense` at all, and whoever licensed it first wins.
 *
 * **Where the licence comes from**, in order:
 * 1. Already licensed by the app or another library: left alone.
 * 2. The app's manifest: `<meta-data>` [COMPANY_META] and [KEY_META]. For an app that uses its
 *    own MTE build, whose licence differs from the public one. SocketX reads the same names.
 * 3. The public licence built into this library, which the public MTE build accepts.
 */
internal object MteLicense {

    const val COMPANY_META = "com.eclypses.mte.LICENSE_COMPANY"
    const val KEY_META = "com.eclypses.mte.LICENSE_KEY"

    /** Where the licence used for this process came from. */
    sealed class Source {
        object AlreadyLicensed : Source()
        data class AppConfiguration(val company: String, val key: String) : Source() {
            override fun toString() = "AppConfiguration(company=$company)"   // never log the key
        }
        object BuiltIn : Source()
        /** One of the two meta-data entries without the other. */
        data class Incomplete(val missing: String) : Source()
    }

    /** The licence the app's configuration asks for. Pure, so it is unit-testable. */
    fun sourceFrom(company: Any?, key: Any?): Source {
        val c = company?.toString()?.trim().orEmpty()
        val k = key?.toString()?.trim().orEmpty()
        return when {
            c.isEmpty() && k.isEmpty() -> Source.BuiltIn
            c.isNotEmpty() && k.isNotEmpty() -> Source.AppConfiguration(c, k)
            k.isEmpty() -> Source.Incomplete(KEY_META)
            else -> Source.Incomplete(COMPANY_META)
        }
    }

    /** Why the licence failed, phrased for the developer. */
    fun failureMessage(source: Source): String = when (source) {
        Source.AlreadyLicensed -> "MTE license check failed."
        is Source.AppConfiguration ->
            "MTE license check failed: this MTE build refused the license for \"${source.company}\" " +
                "from the app manifest ($COMPANY_META, $KEY_META). Check both values against the " +
                "license that came with your MTE build."
        Source.BuiltIn ->
            "MTE license check failed: this MTE build refused the public license built into Relay. " +
                "If the app uses its own MTE build, put that build's license in the app manifest as " +
                "<meta-data> $COMPANY_META and $KEY_META, or call MteBase.initLicense before using Relay."
        is Source.Incomplete ->
            "MTE license check failed: the app manifest sets one of $COMPANY_META and $KEY_META " +
                "but not ${source.missing}. Set both, or neither to use the public license."
    }

    @Volatile
    private var configured: Source? = null

    /**
     * Reads the app's manifest. Called by `Relay.getInstance` before the first licence check;
     * a path that reaches MTE without a Context uses the built-in licence.
     */
    fun configure(context: Context) {
        if (configured != null) return
        configured = try {
            val app = context.applicationContext ?: context
            @Suppress("DEPRECATION")
            val meta = app.packageManager.getApplicationInfo(app.packageName, PackageManager.GET_META_DATA).metaData
            @Suppress("DEPRECATION")
            sourceFrom(meta?.get(COMPANY_META), meta?.get(KEY_META))
        } catch (e: Exception) {
            Source.BuiltIn
        }
    }

    private val outcome: kotlin.Pair<Boolean, Source> by lazy {
        if (isUsable()) return@lazy true to Source.AlreadyLicensed
        val source = configured ?: Source.BuiltIn
        val licensed = when (source) {
            is Source.AppConfiguration -> MteBase.initLicense(source.company, source.key).also {
                if (it) LogHelper.info("MteLicense", "MTE ${MteBase.getVersion()} licensed to \"${source.company}\" from the app manifest")
            }
            Source.BuiltIn -> MteBase.initLicense(RelaySettings.licenseCompanyName, RelaySettings.licenseKey)
            else -> false
        }
        if (!licensed) LogHelper.error("MteLicense", failureMessage(source))
        licensed to source
    }

    /** True once the licence is settled and MTE works. */
    val initialized: Boolean get() = outcome.first

    /** @throws RelayException naming the cause when the licence is refused. */
    fun require() {
        if (!outcome.first) throw RelayException("MteLicense", failureMessage(outcome.second))
    }

    /** Whether MTE already works in this process: an encoder can be created and instantiated. */
    fun isUsable(): Boolean = try {
        val enc = MteMkeEnc()
        enc.setEntropy(com.eclypses.mte.wire.MteProfile.PROBE_ENTROPY.copyOf())
        enc.setNonce(com.eclypses.mte.wire.MteProfile.PROBE_NONCE)
        enc.instantiate(com.eclypses.mte.wire.MteProfile.PROBE_PERSONALIZATION) == MteStatus.mte_status_success
    } catch (e: Throwable) {
        false
    }
}
