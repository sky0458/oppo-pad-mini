package io.github.externalvnc.repo.manager.rfb.quality;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;
import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingCapabilities.FallbackReason;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.domain.EncodingFallbackState;
import io.github.externalvnc.repo.manager.rfb.codec.CopyRectDecoder;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingRegistry;
import io.github.externalvnc.repo.manager.rfb.codec.PixelFormat;
import io.github.externalvnc.repo.manager.rfb.codec.RawDecoder;
import io.github.externalvnc.repo.manager.rfb.codec.ZlibDecoder;
import io.github.externalvnc.repo.manager.rfb.codec.ZrleDecoder;
import io.github.externalvnc.repo.manager.rfb.codec.ard.ArdThousandsDecoder;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

/** Covers UT-03 and UT-34: encoding negotiation rules, capability states and bounded fallback. */
public class EncodingPolicyAndFallbackTest {
    private static EncodingRegistry fullRegistry(boolean apple) {
        EncodingRegistry registry = new EncodingRegistry();
        registry.register(new RawDecoder());
        registry.register(new CopyRectDecoder());
        registry.register(new ZlibDecoder());
        registry.register(new ZrleDecoder());
        if (apple) registry.register(new ArdThousandsDecoder());
        return registry;
    }

    @Test public void autoAndCompatibleMatchBaselineAndNeverAdvertiseAppleToStandardServers() throws Exception {
        // UT-03
        try (EncodingRegistry stdReg = fullRegistry(false); EncodingRegistry appleReg = fullRegistry(true)) {
            assertArrayEquals(new int[]{6, 1, 0, -223, -308},
                    EncodingPolicy.buildEncodings(EncodingMode.AUTO, false, stdReg));
            assertArrayEquals(new int[]{6, 1, 0, -223, -308},
                    EncodingPolicy.buildEncodings(EncodingMode.COMPATIBLE, false, stdReg));
            assertArrayEquals(new int[]{6, 1, 0, -223, -308, 1101, 1105},
                    EncodingPolicy.buildEncodings(EncodingMode.AUTO, true, appleReg));

            // ZRLE preferred on standard & Apple
            assertArrayEquals(new int[]{16, 6, 1, 0, -223, -308},
                    EncodingPolicy.buildEncodings(EncodingMode.ZRLE_PREFERRED, false, stdReg));
            assertArrayEquals(new int[]{16, 6, 1, 0, -223, -308, 1101, 1105},
                    EncodingPolicy.buildEncodings(EncodingMode.ZRLE_PREFERRED, true, appleReg));

            // ARD Thousands preferred MUST NOT advertise 1002 or Apple pseudo-encodings to standard VNC!
            int[] stdWithArdPref = EncodingPolicy.buildEncodings(EncodingMode.ARD_THOUSANDS_PREFERRED, false, stdReg);
            assertArrayEquals(new int[]{16, 6, 1, 0, -223, -308}, stdWithArdPref);
            for (int enc : stdWithArdPref) assertFalse(EncodingId.isAppleEncoding(enc));

            // ARD Thousands preferred on Apple server advertises 1002 first, never unimplemented MVS (1011).
            int[] appleWithArdPref = EncodingPolicy.buildEncodings(EncodingMode.ARD_THOUSANDS_PREFERRED, true, appleReg);
            assertArrayEquals(new int[]{1002, 16, 6, 1, 0, -223, -308, 1101, 1105}, appleWithArdPref);
            for (int enc : appleWithArdPref) assertNotEquals(EncodingId.ARD_MVS, enc);

            // Verify SetEncodings wire format and capabilities distinction (supported vs advertised vs observed).
            ByteArrayOutputStream wire = new ByteArrayOutputStream();
            EncodingCapabilities caps = EncodingNegotiator.negotiate(
                    new DataOutputStream(wire), EncodingMode.ARD_THOUSANDS_PREFERRED, true,
                    PixelFormat.RGB565_LE, appleReg);
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(wire.toByteArray()));
            assertEquals(2, in.readUnsignedByte());
            assertEquals(0, in.readUnsignedByte());
            assertEquals(9, in.readUnsignedShort());
            assertEquals(1002, in.readInt());
            assertEquals(16, in.readInt());
            assertTrue(caps.observed().isEmpty());
            assertFalse(caps.observedArdThousands());
            assertTrue(caps.verified().contains(EncodingId.ZLIB));
            assertFalse(caps.verified().contains(EncodingId.ARD_THOUSANDS));

            EncodingCapabilities observed = caps.withObserved(EncodingId.ARD_THOUSANDS);
            assertTrue(observed.observedArdThousands());
            assertEquals(List.of("ARD Thousands"), observed.observedNames());
            assertTrue(caps.isAllowedEncoding(EncodingId.RAW));
            assertTrue(caps.isAllowedEncoding(EncodingId.ARD_THOUSANDS));

            // Compatible mode must NOT allow unadvertised ZRLE (16) or ARD Thousands (1002), while allowing Raw (0).
            ByteArrayOutputStream compatWire = new ByteArrayOutputStream();
            EncodingCapabilities compatCaps = EncodingNegotiator.negotiate(
                    new DataOutputStream(compatWire), EncodingMode.COMPATIBLE, true,
                    PixelFormat.RGB565_LE, appleReg);
            assertTrue(compatCaps.clientSupported().contains(EncodingId.ZRLE));
            assertTrue(compatCaps.clientSupported().contains(EncodingId.ARD_THOUSANDS));
            assertTrue(compatCaps.isAllowedEncoding(EncodingId.RAW));
            assertTrue(compatCaps.isAllowedEncoding(EncodingId.ZLIB));
            assertFalse(compatCaps.isAllowedEncoding(EncodingId.ZRLE));
            assertFalse(compatCaps.isAllowedEncoding(EncodingId.ARD_THOUSANDS));
        }
    }

    @Test public void fallbackStateAttributesStrictlyToExperimentalEncodingsAndIgnoresStallsAndBaselineErrors() {
        // UT-34 + P1 Issue 2 regression
        EncodingFallbackState state = new EncodingFallbackState();
        state.reset(EncodingMode.ARD_THOUSANDS_PREFERRED);
        assertEquals(EncodingMode.ARD_THOUSANDS_PREFERRED, state.configuredMode());
        assertEquals(EncodingMode.ARD_THOUSANDS_PREFERRED, state.effectiveMode());

        // Auth failure never triggers encoding fallback.
        assertFalse(state.evaluateFailure(BusinessException.authRejected(AuthMode.MAC_ACCOUNT), true, false));
        assertEquals(0, state.fallbackCount());

        // Network errors, pre-seed weak-network TRANSPORT_STALLED, and generic PROTOCOL_ERROR must NOT downgrade encoding.
        assertFalse(state.evaluateFailure(new BusinessException(Code.CONNECTION_FAILED), true, false));
        assertFalse(state.evaluateFailure(new BusinessException(Code.CONNECTION_FAILED), true, true));
        assertFalse(state.evaluateFailure(new BusinessException(Code.TRANSPORT_STALLED), true, false));
        assertFalse(state.evaluateFailure(new BusinessException(Code.PROTOCOL_ERROR), true, false));
        assertEquals(0, state.fallbackCount());
        assertEquals(EncodingMode.ARD_THOUSANDS_PREFERRED, state.effectiveMode());

        // Baseline encoding decode errors (Zlib/Raw/CopyRect) must NOT blame experimental encodings.
        assertFalse(state.evaluateFailure(
                BusinessException.encodingFailure(EncodingId.ZLIB, "CORRUPT_STREAM", null), true, false));
        assertFalse(state.evaluateFailure(
                BusinessException.encodingFailure(EncodingId.RAW, "INVALID_BOUNDS", null), true, false));
        assertFalse(state.evaluateFailure(
                BusinessException.encodingFailure(EncodingId.COPY_RECT, "INVALID_BOUNDS", null), true, false));
        assertEquals(0, state.fallbackCount());
        assertEquals(EncodingMode.ARD_THOUSANDS_PREFERRED, state.effectiveMode());

        // ARD Thousands (1002) decode error on Apple -> steps down to ZRLE_PREFERRED.
        assertTrue(state.evaluateFailure(
                BusinessException.encodingFailure(EncodingId.ARD_THOUSANDS, "CORRUPT_STREAM", null), true, true));
        assertEquals(EncodingMode.ARD_THOUSANDS_PREFERRED, state.configuredMode()); // Saved pref unchanged.
        assertEquals(EncodingMode.ZRLE_PREFERRED, state.effectiveMode());
        assertEquals(1, state.fallbackCount());
        assertEquals(FallbackReason.DECODE_ERROR, state.lastReason());
        assertTrue(state.failedEncodings().contains(EncodingId.ARD_THOUSANDS));

        // Subsequent ZRLE (16) decode error -> steps down to COMPATIBLE.
        assertTrue(state.evaluateFailure(
                BusinessException.encodingFailure(EncodingId.ZRLE, "INVALID_DATA", null), true, false));
        assertEquals(EncodingMode.COMPATIBLE, state.effectiveMode());
        assertEquals(2, state.fallbackCount());
        assertEquals(FallbackReason.DECODE_ERROR, state.lastReason());
        assertTrue(state.failedEncodings().contains(EncodingId.ZRLE));

        // Already at COMPATIBLE -> no further fallback (prevents infinite loops).
        assertFalse(state.evaluateFailure(
                BusinessException.encodingFailure(EncodingId.ZLIB, "CORRUPT_STREAM", null), true, false));
        assertEquals(2, state.fallbackCount());

        // ZRLE (16) failure while on ARD_THOUSANDS_PREFERRED must skip ZRLE_PREFERRED and jump straight to COMPATIBLE!
        state.reset(EncodingMode.ARD_THOUSANDS_PREFERRED);
        assertTrue(state.evaluateFailure(
                BusinessException.encodingFailure(EncodingId.ZRLE, "CORRUPT_STREAM", null), true, false));
        assertEquals(EncodingMode.COMPATIBLE, state.effectiveMode());
        assertEquals(1, state.fallbackCount());
        assertEquals(FallbackReason.DECODE_ERROR, state.lastReason());

        // UNADVERTISED_ENCODING under experimental mode jumps straight to COMPATIBLE.
        state.reset(EncodingMode.ZRLE_PREFERRED);
        assertTrue(state.evaluateFailure(
                BusinessException.encodingFailure(EncodingId.ARD_THOUSANDS, "UNADVERTISED_ENCODING", null), true, false));
        assertEquals(EncodingMode.COMPATIBLE, state.effectiveMode());
        assertEquals(FallbackReason.UNADVERTISED_ENCODING, state.lastReason());

        // UNKNOWN_ENCODING under experimental mode jumps straight to COMPATIBLE.
        state.reset(EncodingMode.ARD_THOUSANDS_PREFERRED);
        assertTrue(state.evaluateFailure(
                BusinessException.encodingFailure(999, "UNKNOWN_ENCODING", null), false, false));
        assertEquals(EncodingMode.COMPATIBLE, state.effectiveMode());
        assertEquals(FallbackReason.UNKNOWN_ENCODING, state.lastReason());
        assertFalse(state.evaluateFailure(
                BusinessException.encodingFailure(EncodingId.ZLIB, "INVALID_DATA", null), false, false));
    }
}
