package io.github.externalvnc.common;

import io.github.externalvnc.common.RemoteResolution.Size;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.regex.Pattern;

/** A local record of a completed resize and restore on one advertised screen. */
public record ResolutionQualification(String endpoint, boolean apple, int screen, int flags,
                                      Size original, int modes) {
    private static final Pattern FORMAT = Pattern.compile(
            "EVNC1\\.([0-9a-f]{32})\\.([AR])\\.([0-9a-f]{1,8})\\.([0-9a-f]{1,8})\\.(\\d{1,5})\\.(\\d{1,5})\\.([1-3])");
    public static final Size QHD = new Size(2560, 1440);
    public static final Size FHD = new Size(1920, 1080);

    public static String endpointKey(String host, int port) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            byte[] key = digest.digest((host.trim().toLowerCase(Locale.ROOT) + "/" + port)
                    .getBytes(StandardCharsets.UTF_8));
            var text = new StringBuilder(32);
            for (int i = 0; i < 16; i++) text.append(Integer.toHexString(256 | Byte.toUnsignedInt(key[i])).substring(1));
            return text.toString();
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }

    public static int mode(Size target) {
        if (QHD.equals(target)) return 1;
        return FHD.equals(target) ? 2 : 0;
    }

    public static boolean smaller(Size candidate, Size source) {
        return candidate.width() * (long) candidate.height() < source.width() * (long) source.height()
                && candidate.width() * (long) source.height() == source.width() * (long) candidate.height();
    }

    public boolean allows(Size target) {
        return original.equals(target) || ((modes & mode(target)) != 0 && smaller(target, original));
    }

    public Size step(Size current, boolean lower) {
        return allows(current) ? (lower ? lowerThan(current) : higherThan(current)) : null;
    }

    private Size lowerThan(Size current) {
        if (allows(QHD) && smaller(QHD, current)) return QHD;
        return allows(FHD) && smaller(FHD, current) ? FHD : null;
    }

    private Size higherThan(Size current) {
        if (allows(QHD) && smaller(current, QHD) && smaller(QHD, original)) return QHD;
        return smaller(current, original) ? original : null;
    }

    public String encode() {
        return "EVNC1." + endpoint + (apple ? ".A." : ".R.")
                + Integer.toUnsignedString(screen, 16) + "." + Integer.toUnsignedString(flags, 16)
                + "." + original.width() + "." + original.height() + "." + modes;
    }

    public static ResolutionQualification parse(String input) {
        if (input == null || input.length() > 96) return null;
        var values = FORMAT.matcher(input.trim());
        if (!values.matches()) return null;
        int width = Integer.parseInt(values.group(5)), height = Integer.parseInt(values.group(6));
        if (width <= 0 || height <= 0 || width * (long) height > 16_777_216L) return null;
        var proof = new ResolutionQualification(values.group(1), values.group(2).equals("A"),
                Integer.parseUnsignedInt(values.group(3), 16), Integer.parseUnsignedInt(values.group(4), 16),
                new Size(width, height), Integer.parseInt(values.group(7)));
        return proof.step(proof.original(), true) == null ? null : proof;
    }
}
