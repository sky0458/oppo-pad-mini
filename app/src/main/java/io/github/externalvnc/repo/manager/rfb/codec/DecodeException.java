package io.github.externalvnc.repo.manager.rfb.codec;

import java.io.IOException;

/** Structured protocol/codec decoding failure for one RFB rectangle. */
public final class DecodeException extends IOException {
    public enum Reason {
        UNKNOWN_ENCODING,
        UNADVERTISED_ENCODING,
        INVALID_BOUNDS,
        INVALID_LENGTH,
        INVALID_DATA,
        TRUNCATED_STREAM,
        CORRUPT_STREAM,
        UNSUPPORTED_FORMAT
    }

    private final Reason reason;
    private final int encodingId;

    public DecodeException(Reason reason, int encodingId, String message) {
        this(reason, encodingId, message, null);
    }

    public DecodeException(Reason reason, int encodingId, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
        this.encodingId = encodingId;
    }

    public Reason reason() { return reason; }
    public int encodingId() { return encodingId; }
}
