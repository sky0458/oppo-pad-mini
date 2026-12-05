package io.github.externalvnc.common;

/** The known initiator or failing stage of a transport close. */
public enum TransportCloseReason {
    USER_DISCONNECT, MANUAL_RECONNECT, LIFECYCLE, WATCHDOG, READER_IO, WRITER_IO,
    PROTOCOL, AUTHENTICATION, UNKNOWN
}
