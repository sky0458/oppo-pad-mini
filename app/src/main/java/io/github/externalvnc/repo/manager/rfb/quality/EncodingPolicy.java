package io.github.externalvnc.repo.manager.rfb.quality;

import io.github.externalvnc.common.EncodingMode;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingId;
import io.github.externalvnc.repo.manager.rfb.codec.EncodingRegistry;
import java.util.ArrayList;
import java.util.List;

/**
 * Translates an EncodingMode and server type into an ordered RFB SetEncodings candidate list.
 * Guarantees that unimplemented encodings are never advertised and Apple encodings are never
 * advertised to standard RFB servers.
 */
public final class EncodingPolicy {
    private EncodingPolicy() { }

    public static EncodingMode resolveEffectiveMode(EncodingMode requested, boolean appleServer) {
        EncodingMode resolved = requested == null ? EncodingMode.COMPATIBLE : requested.resolveDefault();
        if ((resolved == EncodingMode.ARD_THOUSANDS_PREFERRED || resolved == EncodingMode.ARD_MVS_PREFERRED)
                && !appleServer) {
            return EncodingMode.ZRLE_PREFERRED;
        }
        return resolved;
    }

    public static int[] buildEncodings(EncodingMode requested, boolean appleServer, EncodingRegistry registry) {
        EncodingMode effective = resolveEffectiveMode(requested, appleServer);
        int[] candidates = switch (effective) {
            case AUTO, COMPATIBLE -> new int[]{
                    EncodingId.ZLIB, EncodingId.COPY_RECT, EncodingId.RAW
            };
            case ZRLE_PREFERRED -> new int[]{
                    EncodingId.ZRLE, EncodingId.ZLIB, EncodingId.COPY_RECT, EncodingId.RAW
            };
            case ARD_THOUSANDS_PREFERRED -> new int[]{
                    EncodingId.ARD_THOUSANDS, EncodingId.ZRLE, EncodingId.ZLIB,
                    EncodingId.COPY_RECT, EncodingId.RAW
            };
            case ARD_MVS_PREFERRED -> new int[]{
                    EncodingId.ARD_MVS, EncodingId.ARD_THOUSANDS, EncodingId.ZRLE,
                    EncodingId.ZLIB, EncodingId.COPY_RECT, EncodingId.RAW
            };
        };

        List<Integer> selected = new ArrayList<>(candidates.length + 4);
        for (int id : candidates) {
            if (EncodingId.isAppleEncoding(id) && !appleServer) continue;
            if (!registry.supports(id)) continue;
            selected.add(id);
        }
        // Standard pseudo-encodings required for resize and multi-display geometry.
        selected.add(EncodingId.DESKTOP_SIZE);
        selected.add(EncodingId.EXTENDED_DESKTOP_SIZE);
        if (appleServer) {
            selected.add(EncodingId.ARD_DISPLAY_INFO);
            selected.add(EncodingId.ARD_DISPLAY_INFO_2);
        }
        int[] result = new int[selected.size()];
        for (int i = 0; i < selected.size(); i++) result[i] = selected.get(i);
        return result;
    }
}
