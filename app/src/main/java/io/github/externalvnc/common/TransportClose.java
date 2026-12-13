package io.github.externalvnc.common;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/** Socket close evidence with controlled detail fields and monotonic ages. */
public record TransportClose(TransportCloseReason reason, TransportCloseReason requested,
                             BusinessException.Code code, String exceptionType, String detail,
                             long rxAgeMs, long txAgeMs) {
    private static final Map<String, String> DETAIL_SOURCES = detailSources();

    private static Map<String, String> detailSources() {
        Map<String, String> sources = new HashMap<>(24);
        sources.put("END_OF_STREAM", "PEER_EOF");
        sources.put("NETWORK_RESTRICTED", "OS_BG_RESTRICT");
        sources.put("NATIVE_CANCELLED", "LOCAL_CLOSE");
        sources.put("SOCKET_CLOSED", "LOCAL_CLOSE");
        sources.put("CHANNEL_CLOSED", "LOCAL_CLOSE");
        sources.put("CHANNEL_ASYNC_CLOSED", "LOCAL_CLOSE");
        sources.put("CHANNEL_INTERRUPTED", "LOCAL_CLOSE");
        sources.put("CONNECTION_ABORTED", "NETWORK_OR_OS");
        sources.put("CONNECTION_RESET", "NETWORK_OR_OS");
        sources.put("TIMEOUT", "NETWORK_OR_OS");
        sources.put("NETWORK_UNREACHABLE", "NETWORK_OR_OS");
        sources.put("HOST_UNREACHABLE", "NETWORK_OR_OS");
        sources.put("NETWORK_DOWN", "NETWORK_OR_OS");
        sources.put("BROKEN_PIPE", "NETWORK_OR_OS");
        sources.put("NOT_CONNECTED", "NETWORK_OR_OS");
        return Collections.unmodifiableMap(sources);
    }

    /** Controlled attribution distinguishing app-requested closes from peer EOF, OS restriction, or network drops. */
    public String closeSource() {
        if (requested != null && requested != TransportCloseReason.UNKNOWN) return "APP_" + requested.name();
        String mapped = detail == null ? null : DETAIL_SOURCES.get(detail);
        if (mapped != null) return mapped;
        return reason == null ? "UNKNOWN" : reason.name();
    }
}
