package app.morsecode.transport.nearby.pipe

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

public class NearbyEnvelopeCodecTest {

    private val instance = ByteArray(NearbyEnvelopeCodec.CONNECTION_INSTANCE_BYTES) { (it + 1).toByte() }

    @Test
    public fun roundTripPreservesAllFields() {
        val payload = byteArrayOf(9, 8, 7, 6, 5)
        val encoded = NearbyEnvelopeCodec.encode(
            instance, NearbyEnvelopeCodec.DIRECTION_INITIATOR_TO_RESPONDER, 42L, payload,
        )
        requireNotNull(encoded)
        val decoded = NearbyEnvelopeCodec.decode(encoded)
        assertTrue(decoded is NearbyEnvelopeCodec.DecodeResult.Valid)
        val env = (decoded as NearbyEnvelopeCodec.DecodeResult.Valid).envelope
        assertArrayEquals(instance, env.connectionInstanceId)
        assertEquals(NearbyEnvelopeCodec.DIRECTION_INITIATOR_TO_RESPONDER, env.direction)
        assertEquals(42L, env.sequence)
        assertArrayEquals(payload, env.payload)
        assertEquals(NearbyEnvelopeCodec.HEADER_SIZE_BYTES + payload.size, encoded.size)
    }

    @Test
    public fun emptyPayloadRoundTrips() {
        val encoded = NearbyEnvelopeCodec.encode(
            instance, NearbyEnvelopeCodec.DIRECTION_RESPONDER_TO_INITIATOR, 0L, ByteArray(0),
        )
        requireNotNull(encoded)
        assertEquals(NearbyEnvelopeCodec.HEADER_SIZE_BYTES, encoded.size)
        val decoded = NearbyEnvelopeCodec.decode(encoded)
        assertTrue(decoded is NearbyEnvelopeCodec.DecodeResult.Valid)
        assertEquals(0, (decoded as NearbyEnvelopeCodec.DecodeResult.Valid).envelope.payload.size)
    }

    @Test
    public fun oversizePayloadEncodesToNullNotTruncation() {
        val tooBig = ByteArray(NearbyEnvelopeCodec.MAX_PAYLOAD_BYTES + 1)
        assertNull(
            NearbyEnvelopeCodec.encode(
                instance, NearbyEnvelopeCodec.DIRECTION_INITIATOR_TO_RESPONDER, 0L, tooBig,
            ),
        )
        val atCap = ByteArray(NearbyEnvelopeCodec.MAX_PAYLOAD_BYTES)
        assertTrue(
            NearbyEnvelopeCodec.encode(
                instance, NearbyEnvelopeCodec.DIRECTION_INITIATOR_TO_RESPONDER, 0L, atCap,
            ) != null,
        )
    }

    @Test
    public fun corruptMagicVersionFlagsAndDirectionAreInvalid() {
        val encoded = NearbyEnvelopeCodec.encode(
            instance, NearbyEnvelopeCodec.DIRECTION_INITIATOR_TO_RESPONDER, 1L, byteArrayOf(1),
        ) ?: error("encode failed")
        fun invalid(mutated: ByteArray) {
            assertTrue(
                NearbyEnvelopeCodec.decode(mutated) is NearbyEnvelopeCodec.DecodeResult.Invalid,
            )
        }
        invalid(encoded.copyOf().also { it[0] = 0 })
        invalid(encoded.copyOf().also { it[4] = 99 })
        invalid(encoded.copyOf().also { it[5] = 1 })
        invalid(encoded.copyOf().also { it[22] = 7 })
        invalid(encoded.copyOf().also { it[23] = 0x80.toByte() }) // sequence sign bit: negative
    }

    @Test
    public fun declaredLengthDisagreementIsInvalidWithoutAllocation() {
        val encoded = NearbyEnvelopeCodec.encode(
            instance, NearbyEnvelopeCodec.DIRECTION_INITIATOR_TO_RESPONDER, 1L, byteArrayOf(1, 2, 3),
        ) ?: error("encode failed")
        // Header claims more than the buffer holds.
        val lying = encoded.copyOf()
        lying[34] = 100
        assertTrue(NearbyEnvelopeCodec.decode(lying) is NearbyEnvelopeCodec.DecodeResult.Invalid)
        // Header claims less than the buffer holds (trailing bytes are never a resync point).
        val trailing = encoded.copyOf(encoded.size + 1)
        assertTrue(NearbyEnvelopeCodec.decode(trailing) is NearbyEnvelopeCodec.DecodeResult.Invalid)
        // Truncated below header size.
        assertTrue(
            NearbyEnvelopeCodec.decode(encoded.copyOf(10)) is NearbyEnvelopeCodec.DecodeResult.Invalid,
        )
        // Declared length beyond the cap even though the buffer is short.
        val huge = encoded.copyOf()
        huge[31] = 0x7F
        huge[32] = 0xFF.toByte()
        huge[33] = 0xFF.toByte()
        huge[34] = 0xFF.toByte()
        assertTrue(NearbyEnvelopeCodec.decode(huge) is NearbyEnvelopeCodec.DecodeResult.Invalid)
    }

    @Test
    public fun decodedPayloadIsACopyNotTheInput() {
        val encoded = NearbyEnvelopeCodec.encode(
            instance, NearbyEnvelopeCodec.DIRECTION_INITIATOR_TO_RESPONDER, 3L, byteArrayOf(5, 6),
        ) ?: error("encode failed")
        val decoded = NearbyEnvelopeCodec.decode(encoded) as NearbyEnvelopeCodec.DecodeResult.Valid
        encoded[NearbyEnvelopeCodec.HEADER_SIZE_BYTES] = 99
        assertEquals(5, decoded.envelope.payload[0].toInt())
    }
}
