package io.github.externalvnc.repo.manager.rfb.quality;

import io.github.externalvnc.common.EncodingCapabilities;
import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingRegistry;
import io.github.externalvnc.repo.manager.rfb.codec.PixelFormat;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Serializes RFB SetEncodings (message type 2) and builds the initial EncodingCapabilities state. */
public final class EncodingNegotiator {
    private static final Set<Integer> VERIFIED_BASELINE = Set.of(
            EncodingId.ZLIB, EncodingId.COPY_RECT, EncodingId.RAW);

    private EncodingNegotiator() { }

    public static EncodingCapabilities negotiate(DataOutputStream output, EncodingMode requestedMode,
                                                 boolean appleServer, PixelFormat pixelFormat,
                                                 EncodingRegistry registry) throws IOException {
        EncodingMode configured = requestedMode == null ? EncodingMode.AUTO : requestedMode;
        EncodingMode effective = EncodingPolicy.resolveEffectiveMode(configured, appleServer);
        int[] encodings = EncodingPolicy.buildEncodings(configured, appleServer, registry);

        writeSetEncodings(output, encodings);

        List<Integer> advertised = new ArrayList<>(encodings.length);
        for (int encoding : encodings) advertised.add(encoding);

        Set<Integer> verified = new LinkedHashSet<>();
        for (int id : VERIFIED_BASELINE) {
            if (registry.supports(id)) verified.add(id);
        }
        return new EncodingCapabilities(
                configured, effective, appleServer, pixelFormat.label(),
                registry.registeredIds(), advertised, Collections.emptySet(),
                verified, Collections.emptySet(), 0, EncodingCapabilities.FallbackReason.NONE);
    }

    /** Writes a standard RFB SetEncodings (message type 2) packet and flushes the stream. */
    public static void writeSetEncodings(DataOutputStream output, int[] encodings) throws IOException {
        output.writeByte(2); // SetEncodings
        output.writeByte(0); // padding
        output.writeShort(encodings.length);
        for (int encoding : encodings) {
            output.writeInt(encoding);
        }
        output.flush();
    }
}
