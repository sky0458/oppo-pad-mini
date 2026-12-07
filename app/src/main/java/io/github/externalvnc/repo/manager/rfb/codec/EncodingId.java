package io.github.externalvnc.repo.manager.rfb.codec;

/** RFB and Apple Screen Sharing encoding identifiers (RFC 6143 and Apple 003.889 extensions). */
public final class EncodingId {
    public static final int RAW = 0;
    public static final int COPY_RECT = 1;
    public static final int ZLIB = 6;
    public static final int ZRLE = 16;

    // Apple Remote Desktop / Screen Sharing pixel encodings.
    public static final int ARD_HALFTONE = 1000;
    public static final int ARD_GRAY16 = 1001;
    public static final int ARD_THOUSANDS = 1002;
    public static final int ARD_MVS = 1011;

    // Standard RFB pseudo-encodings.
    public static final int DESKTOP_SIZE = -223;
    public static final int EXTENDED_DESKTOP_SIZE = -308;

    // Apple Screen Sharing pseudo-encodings.
    public static final int POINTER_POS = -232;
    public static final int ARD_CURSOR_POS = 1100;
    public static final int ARD_DISPLAY_INFO = 1101;
    public static final int ARD_CURSOR_ALPHA = 1104;
    public static final int ARD_DISPLAY_INFO_2 = 1105;

    private EncodingId() { }

    public static boolean isAppleEncoding(int id) {
        return id == ARD_HALFTONE || id == ARD_GRAY16 || id == ARD_THOUSANDS || id == ARD_MVS
                || id == POINTER_POS || id == ARD_CURSOR_POS || id == ARD_DISPLAY_INFO
                || id == ARD_CURSOR_ALPHA || id == ARD_DISPLAY_INFO_2;
    }

    public static boolean isPixelEncoding(int id) {
        return id == RAW || id == COPY_RECT || id == ZLIB || id == ZRLE
                || id == ARD_HALFTONE || id == ARD_GRAY16 || id == ARD_THOUSANDS || id == ARD_MVS;
    }

    /** Reference raw bytes per pixel used to compute comparable compression efficiency. */
    public static int referenceBytesPerPixel(int id, PixelFormat format) {
        if (id == COPY_RECT || id == ARD_MVS) return 0;
        if (id == ARD_THOUSANDS) return 2;
        return format.bytesPerPixel();
    }

    public static String name(int id) {
        return switch (id) {
            case RAW -> "Raw";
            case COPY_RECT -> "CopyRect";
            case ZLIB -> "Zlib";
            case ZRLE -> "ZRLE";
            case ARD_HALFTONE -> "ARD Halftone";
            case ARD_GRAY16 -> "ARD Gray16";
            case ARD_THOUSANDS -> "ARD Thousands";
            case ARD_MVS -> "ARD MVS";
            case DESKTOP_SIZE -> "DesktopSize";
            case EXTENDED_DESKTOP_SIZE -> "ExtendedDesktopSize";
            case POINTER_POS -> "PointerPos";
            case ARD_CURSOR_POS -> "ARD CursorPos";
            case ARD_DISPLAY_INFO -> "ARD DisplayInfo";
            case ARD_CURSOR_ALPHA -> "ARD CursorAlpha";
            case ARD_DISPLAY_INFO_2 -> "ARD DisplayInfo2";
            default -> "Encoding(" + id + ")";
        };
    }
}
