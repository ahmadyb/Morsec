/*
 * Milestone 10 — honest Play services availability for Nearby Connections.
 *
 * The master prompt requires the transport to explain, in the UI, when Google Play services is
 * missing or outdated instead of guessing or silently falling back. This checker only *reports*:
 * it never installs, updates, disables, or prompts through GMS APIs, and it never treats an
 * availability answer as a peer identity or a security decision.
 */
package app.morsecode.transport.nearby

import android.content.Context
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability

/** Why Nearby cannot run right now. The UI maps each value to an honest sentence. */
public enum class NearbyUnavailableReason {
    /** Play services is not installed on this device. */
    MISSING,

    /** Play services is present but updating; advertising/discovery cannot start yet. */
    UPDATING,

    /** Play services is installed but too old for Nearby Connections. */
    UPDATE_REQUIRED,

    /** Play services is disabled on this device. */
    DISABLED,

    /** Play services returned an invalid/unusable result. */
    INVALID,

    /** Any other status. The raw code is carried for diagnostics, never for decisions. */
    UNKNOWN,
}

/** The typed availability answer. [Unavailable.statusCode] is the raw GMS code, for diagnosis only. */
public sealed interface NearbyAvailability {
    public data object Available : NearbyAvailability

    public class Unavailable(
        public val reason: NearbyUnavailableReason,
        public val statusCode: Int,
    ) : NearbyAvailability
}

/**
 * Probes Play services through [GoogleApiAvailability]. The probe is injectable so JVM tests can
 * drive every status code without a device; production uses the singleton directly.
 */
public class NearbyAvailabilityChecker(
    context: Context,
    private val probe: (Context) -> Int = { ctx ->
        GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(ctx)
    },
) {
    private val appContext: Context = context.applicationContext

    public fun check(): NearbyAvailability {
        val code = try {
            probe(appContext)
        } catch (_: RuntimeException) {
            // A throwing probe (missing classes on a hostile ROM) is reported, not guessed over.
            return NearbyAvailability.Unavailable(NearbyUnavailableReason.UNKNOWN, UNKNOWN_CODE)
        }
        return when (code) {
            ConnectionResult.SUCCESS -> NearbyAvailability.Available
            ConnectionResult.SERVICE_MISSING -> unavailable(NearbyUnavailableReason.MISSING, code)
            ConnectionResult.SERVICE_UPDATING -> unavailable(NearbyUnavailableReason.UPDATING, code)
            ConnectionResult.SERVICE_VERSION_UPDATE_REQUIRED ->
                unavailable(NearbyUnavailableReason.UPDATE_REQUIRED, code)
            ConnectionResult.SERVICE_DISABLED -> unavailable(NearbyUnavailableReason.DISABLED, code)
            ConnectionResult.SERVICE_INVALID -> unavailable(NearbyUnavailableReason.INVALID, code)
            else -> unavailable(NearbyUnavailableReason.UNKNOWN, code)
        }
    }

    private fun unavailable(reason: NearbyUnavailableReason, code: Int): NearbyAvailability.Unavailable =
        NearbyAvailability.Unavailable(reason, code)

    private companion object {
        private const val UNKNOWN_CODE: Int = -1
    }
}
