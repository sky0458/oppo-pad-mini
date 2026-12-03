package io.github.externalvnc.common;

/** Ages in milliseconds; -1 means the event has not occurred or the operation is inactive. */
public record TransportProgress(long readAgeMs, long protocolAgeMs, long pixelAgeMs,
                                long messageAgeMs, long readBlockedMs, long writeBlockedMs) { }
