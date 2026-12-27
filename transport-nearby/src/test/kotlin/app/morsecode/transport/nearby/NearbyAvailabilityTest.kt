package app.morsecode.transport.nearby

import android.content.Context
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
        assertEquals(NearbyAvailability.Available, checkerFor(0).check())
    }

    @Test
    public fun documentedCodesMapToHonestReasons() {
        // ConnectionResult codes: 1 missing, 2 updating, 3 version-update-required/disabled by
        // availability family, 9 invalid. The checker maps through ConnectionResult constants;
        // these raw values are the same numbers the constants carry.
        assertEquals(NearbyUnavailableReason.MISSING, reasonFor(1))
        assertEquals(NearbyUnavailableReason.UPDATING, reasonFor(2))
        assertEquals(NearbyUnavailableReason.INVALID, reasonFor(9))
        assertEquals(NearbyUnavailableReason.UNKNOWN, reasonFor(77))
    }

    @Test
    public fun versionUpdateRequiredIsDistinctFromMissing() {
        val required = checkerFor(3).check()
        assertTrue(required is NearbyAvailability.Unavailable)
        val reason = (required as NearbyAvailability.Unavailable).reason
        assertTrue(
            "code 3 must be an update-style reason, was $reason",
            reason == NearbyUnavailableReason.UPDATE_REQUIRED || reason == NearbyUnavailableReason.DISABLED,
        )
        assertEquals(3, required.statusCode)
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
