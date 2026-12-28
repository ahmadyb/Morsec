/*
 * Milestone 10B phase 3 — the Nearby advertised-name codec.
 *
 * The endpoint name is the only identity-binding data a Nearby peer advertises before connecting:
 * instance id, app version and protocol range ride in it and are checked field-by-field against
 * the peer's handshake profile. These tests pin the round trip, the length cap with surrogate-safe
 * truncation of the display name only, separator-bearing names, and rejection of anything that is
 * not a well-formed Morsecode advertisement.
 */

package app.morsecode.transport.lan

import app.morsecode.core.model.TransportKind
import app.morsecode.core.transfer.session.PeerInstanceId
import app.morsecode.core.transfer.session.ProtocolRange
import app.morsecode.core.transfer.session.SessionCapabilities
import app.morsecode.core.transfer.session.SessionPeerProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NearbyAdvertisedNameTest {

    private fun profile(
        displayName: String = "River's Pixel",
        appVersion: String = "1.4.2",
        protocolRange: ProtocolRange = ProtocolRange.CURRENT,
    ): SessionPeerProfile = SessionPeerProfile(
        peerInstanceId = PeerInstanceId("b0000000000000000000000000000002"),
        displayName = displayName,
        appVersion = appVersion,
        protocolRange = protocolRange,
        capabilities = SessionCapabilities.controlOnly(TransportKind.NEARBY),
    )

    @Test
    fun roundTripPreservesIdentityFieldsAndName() {
        val parsed = parseNearbyAdvertisedName(encodeNearbyAdvertisedName(profile()))
        assertNotNull(parsed)
        parsed!!
        assertEquals(PeerInstanceId("b0000000000000000000000000000002"), parsed.peerInstanceId)
        assertEquals("1.4.2", parsed.appVersion)
        assertEquals(ProtocolRange.CURRENT, parsed.protocolRange)
        assertEquals("River's Pixel", parsed.displayName)
    }

    @Test
    fun roundTripPreservesWiderProtocolRange() {
        val range = ProtocolRange(1, 3)
        val parsed = parseNearbyAdvertisedName(encodeNearbyAdvertisedName(profile(protocolRange = range)))
        assertNotNull(parsed)
        assertEquals(range, parsed!!.protocolRange)
    }

    @Test
    fun displayNameContainingSeparatorsRoundTrips() {
        val name = "Pixel | dock | 7"
        val parsed = parseNearbyAdvertisedName(encodeNearbyAdvertisedName(profile(displayName = name)))
        assertNotNull(parsed)
        assertEquals(name, parsed!!.displayName)
    }

    @Test
    fun longDisplayNameTruncatesToCapWithoutLosingIdentity() {
        val longName = "A".repeat(96)
        val encoded = encodeNearbyAdvertisedName(profile(displayName = longName))
        assertTrue("encoded name must fit the cap, was ${encoded.length}", encoded.length <= 128)
        val parsed = parseNearbyAdvertisedName(encoded)
        assertNotNull(parsed)
        parsed!!
        assertEquals(PeerInstanceId("b0000000000000000000000000000002"), parsed.peerInstanceId)
        assertEquals("1.4.2", parsed.appVersion)
        assertTrue(longName.startsWith(parsed.displayName))
        assertTrue(parsed.displayName.isNotEmpty())
    }

    @Test
    fun surrogatePairAtTruncationBoundaryIsNotSplit() {
        // The name is exactly 96 UTF-8 bytes (79 single-byte chars, one 4-byte emoji, 13 tail
        // bytes), so it is a valid profile name; with this profile's 48-char encoding prefix the
        // 128-char cap truncates at 80 name chars — right after the emoji's high surrogate. The
        // encoder must drop the dangling half rather than emit an unparseable name.
        val name = "N".repeat(79) + "🚀" + "T".repeat(13)
        val encoded = encodeNearbyAdvertisedName(profile(displayName = name))
        assertTrue(encoded.length <= 128)
        val parsed = parseNearbyAdvertisedName(encoded)
        assertNotNull(parsed)
        val display = parsed!!.displayName
        assertTrue(
            "parsed name must not end in a dangling surrogate",
            display.isEmpty() || display.last().code !in 0xD800..0xDBFF,
        )
    }

    @Test
    fun nonMorsecodeNamesAreRejected() {
        assertNull(parseNearbyAdvertisedName(""))
        assertNull(parseNearbyAdvertisedName("Pixel 9"))
        assertNull(parseNearbyAdvertisedName("MRV1"))
        assertNull(parseNearbyAdvertisedName("MRV2|b0000000000000000000000000000002|1.4.2|1-1|Pixel"))
        assertNull(parseNearbyAdvertisedName("MRV1|b0000000000000000000000000000002|1.4.2|1-1"))
    }

    @Test
    fun malformedIdentityFieldsAreRejected() {
        // Instance id that is not a 32-char lowercase hex id.
        assertNull(parseNearbyAdvertisedName("MRV1|not-an-id|1.4.2|1-1|Pixel"))
        assertNull(parseNearbyAdvertisedName("MRV1|B0000000000000000000000000000002|1.4.2|1-1|Pixel"))
        // App version outside the safe charset.
        assertNull(parseNearbyAdvertisedName("MRV1|b0000000000000000000000000000002|1.4 beta|1-1|Pixel"))
        // Protocol ranges the contract itself refuses.
        assertNull(parseNearbyAdvertisedName("MRV1|b0000000000000000000000000000002|1.4.2|0-1|Pixel"))
        assertNull(parseNearbyAdvertisedName("MRV1|b0000000000000000000000000000002|1.4.2|3-1|Pixel"))
        assertNull(parseNearbyAdvertisedName("MRV1|b0000000000000000000000000000002|1.4.2|one-two|Pixel"))
        // Blank display name.
        assertNull(parseNearbyAdvertisedName("MRV1|b0000000000000000000000000000002|1.4.2|1-1|"))
    }
}
