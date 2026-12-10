package io.github.externalvnc.common;

/** Socket close evidence with controlled detail fields and monotonic ages. */
public record TransportClose(TransportCloseReason reason, TransportCloseReason requested,
                             BusinessException.Code code, String exceptionType, String detail,
                             long rxAgeMs, long txAgeMs) { }
