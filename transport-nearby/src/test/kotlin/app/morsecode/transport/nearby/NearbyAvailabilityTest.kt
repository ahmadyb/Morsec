package app.morsecode.transport.nearby

import android.content.Context
import com.google.android.gms.common.ConnectionResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
public class NearbyAvailabilityTest {

    private fun checkerFor(code: Int): NearbyAvailabilityChecker =
        NearbyAvailabilityChecker(RuntimeEnvironment.getApplication() as Context) { code }

    private fun reasonFor(code: Int): NearbyUnavailableReason {
        val result = checkerFor(code).check()
        assertTrue("expected Unavailable for code $code, was $result", result is NearbyAvailability.Unavailable)
        return (result as NearbyAvailability.Unavailable).reason
    }

    @Test
    public fun successIsAvailable() {
        assertEquals(NearbyAvailability.Available, checkerFor(ConnectionResult.SUCCESS).check())
    }

    @Test
    public fun documentedCodesMapToHonestReasons() {
        // Through the ConnectionResult constants themselves — never raw integers, whose values
        // are an implementation detail of the resolved play-services-base version.
        assertEquals(NearbyUnavailableReason.MISSING, reasonFor(ConnectionResult.SERVICE_MISSING))
        assertEquals(NearbyUnavailableReason.UPDATING, reasonFor(ConnectionResult.SERVICE_UPDATING))
        assertEquals(
            NearbyUnavailableReason.UPDATE_REQUIRED,
            reasonFor(ConnectionResult.SERVICE_VERSION_UPDATE_REQUIRED),
        )
        assertEquals(NearbyUnavailableReason.DISABLED, reasonFor(ConnectionResult.SERVICE_DISABLED))
        assertEquals(NearbyUnavailableReason.INVALID, reasonFor(ConnectionResult.SERVICE_INVALID))
        assertEquals(NearbyUnavailableReason.UNKNOWN, reasonFor(77))
    }

    @Test
    public fun statusCodeIsCarriedForDiagnostics() {
        val result = checkerFor(ConnectionResult.SERVICE_MISSING).check()
        assertTrue(result is NearbyAvailability.Unavailable)
        assertEquals(
            ConnectionResult.SERVICE_MISSING,
            (result as NearbyAvailability.Unavailable).statusCode,
        )
    }

    @Test
    public fun throwingProbeReportsUnknownInsteadOfGuessing() {
        val checker = NearbyAvailabilityChecker(
            RuntimeEnvironment.getApplication() as Context,
        ) { throw RuntimeException("boom") }
        val result = checker.check()
        assertTrue(result is NearbyAvailability.Unavailable)
        assertEquals(
            NearbyUnavailableReason.UNKNOWN,
            (result as NearbyAvailability.Unavailable).reason,
        )
    }
}
