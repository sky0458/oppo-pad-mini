package io.github.externalvnc.common;

import static io.github.externalvnc.common.EncodingCapabilities.ENCODING_ARD_MVS;
import static io.github.externalvnc.common.EncodingCapabilities.ENCODING_RAW;
import static io.github.externalvnc.common.EncodingCapabilities.ENCODING_ZLIB;
import static io.github.externalvnc.common.EncodingCapabilities.ENCODING_ZRLE;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.EncodingCapabilities.VerificationLevel;
import java.util.List;
import java.util.Set;
import org.junit.Test;

public class EncodingCapabilitiesTest {
    private static final int DESKTOP_SIZE = -223;

    @Test public void immutableHistoryFiltersFailedAndPseudoEncodingsAcrossAbortedSwitch() {
        var original = new EncodingCapabilities(null, null, true, null,
                Set.of(ENCODING_RAW, ENCODING_ZLIB, DESKTOP_SIZE),
                null, List.of(ENCODING_ZLIB, ENCODING_RAW, DESKTOP_SIZE),
                Set.of(ENCODING_ZRLE, ENCODING_ARD_MVS, DESKTOP_SIZE), Set.of(1000, DESKTOP_SIZE),
                Set.of(ENCODING_RAW), Set.of(ENCODING_ARD_MVS), -1, null);
        assertEquals(EncodingMode.AUTO, original.configuredMode());
        assertEquals(EncodingMode.COMPATIBLE, original.effectiveMode());
        assertEquals("RGB565", original.basePixelFormat());
        assertEquals(0, original.fallbackCount());
        assertEquals(Set.of(ENCODING_ZRLE), original.transitionAllowed());
        assertEquals(Set.of(ENCODING_RAW, ENCODING_ZLIB), original.historicallyAdvertised());
        assertEquals(VerificationLevel.SESSION_OBSERVED, original.verificationLevel(1000));
        assertFalse(original.verificationLevels().containsKey(DESKTOP_SIZE));
        assertFalse(original.isAllowedEncoding(ENCODING_ARD_MVS));
        assertEquals(Set.of(ENCODING_ARD_MVS), original.failed());

        var sent = original.withRuntimeSwitchRequested(EncodingMode.ZRLE_PREFERRED)
                .withRuntimeSwitchPending(null, List.of(ENCODING_ZRLE));
        assertEquals(EncodingMode.ZRLE_PREFERRED, sent.pendingTargetMode());
        assertTrue(sent.isAllowedEncoding(ENCODING_ZLIB));
        assertTrue(sent.isAllowedEncoding(ENCODING_ZRLE));
        assertFalse(sent.transitionAllowed().contains(DESKTOP_SIZE));
        var restored = sent.withRuntimeSwitchRolledBack(null, null);
        assertEquals(original.advertised(), restored.advertised());
        assertEquals(original.effectiveMode(), restored.effectiveMode());
        assertTrue(restored.isAllowedEncoding(ENCODING_ZRLE));
        assertNull(restored.pendingTargetMode());
        assertEquals(Set.of(ENCODING_RAW, ENCODING_ZLIB), original.historicallyAdvertised());
    }

    @Test public void staleEvidenceNeverCertifiesUnverifiedOrFailedDecoder() {
        var capabilities = new EncodingCapabilities(EncodingMode.AUTO, EncodingMode.COMPATIBLE, true, "RGB565",
                Set.of(ENCODING_RAW, ENCODING_ARD_MVS), List.of(ENCODING_RAW),
                Set.of(), Set.of(ENCODING_RAW), Set.of(ENCODING_ARD_MVS), 0, null);
        assertSame(capabilities, capabilities.withVerificationLevel(ENCODING_RAW, null));
        var unsupported = capabilities.withVerificationLevel(ENCODING_RAW, VerificationLevel.UNSUPPORTED);
        assertEquals(VerificationLevel.UNSUPPORTED, unsupported.verificationLevel(ENCODING_RAW));
        var after = unsupported.withRuntimeSwitchCommitted(DESKTOP_SIZE)
                .withRuntimeSwitchCommitted(ENCODING_ARD_MVS)
                .withPendingFallback(null, null, 2, EncodingCapabilities.FallbackReason.DECODE_ERROR, null);
        assertEquals(EncodingMode.AUTO, after.configuredMode());
        assertEquals(EncodingMode.COMPATIBLE, after.effectiveMode());
        assertEquals(Set.of(ENCODING_RAW), after.verified());
        assertEquals(VerificationLevel.FAILED, after.verificationLevel(ENCODING_ARD_MVS));
        assertEquals(2, after.fallbackCount());
        assertEquals("ARD Halftone", EncodingCapabilities.encodingName(1000));
        assertEquals("ARD Gray16", EncodingCapabilities.encodingName(1001));
        assertEquals("Encoding(-223)", EncodingCapabilities.encodingName(DESKTOP_SIZE));
        assertTrue(EncodingCapabilities.isPixelEncoding(1000));
        assertTrue(EncodingCapabilities.isPixelEncoding(1001));
    }
}
