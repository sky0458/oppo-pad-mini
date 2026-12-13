package io.github.externalvnc.repo.manager.rfb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.LogLevel;
import io.github.externalvnc.common.SessionMetrics;
import io.github.externalvnc.common.TransportClose;
import io.github.externalvnc.common.TransportCloseReason;
import java.io.EOFException;
import java.io.IOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import org.junit.Test;

public class TransportCloseDiagnosticsTest {
    private final SocketProgress progress = new SocketProgress(new SessionMetrics(System::nanoTime), System::nanoTime);
    private TransportClose lastClose;
    private final DesktopEvents observer = new DesktopEvents() {
        @Override public void onConnected(String name, int width, int height) { }
        @Override public void onFrame(int width, int height, int[] pixels) { }
        @Override public void onError(BusinessException error) { }
        @Override public void onDisconnected() { }
        @Override public void onDiagnostic(LogLevel level, String message) { }
        @Override public void onTransportClose(TransportClose close) { lastClose = close; }
    };

    @Test public void categorizesReaderAndWriterFailuresWithoutCopyingExceptionText() {
        var read = new BusinessException(Code.CONNECTION_FAILED, new EOFException("internal endpoint"));
        TransportCloseDiagnostics.record(observer, progress, read, TransportCloseReason.READER_IO,
                TransportCloseReason.UNKNOWN);
        assertEquals("END_OF_STREAM", lastClose.detail());
        assertEquals(TransportCloseReason.READER_IO, lastClose.reason());
        assertEquals("EOFException", lastClose.exceptionType());
        assertTrue(lastClose.rxAgeMs() >= 0);
        assertEquals(-1, lastClose.txAgeMs());

        detail(new SocketException("Broken pipe"), "BROKEN_PIPE");
        detail(new SocketException("Connection reset by peer"), "CONNECTION_RESET");
        detail(new SocketTimeoutException("internal endpoint"), "TIMEOUT");
        detail(new IOException("internal endpoint"), "UNKNOWN");
    }

    @Test public void categorizesAndroidSocketFailuresAndWrappedChannelCancellation() {
        detail(new IOException("Software caused connection abort"), "CONNECTION_ABORTED");
        detail(new IOException("read failed: ECONNABORTED (Software caused connection abort)"), "CONNECTION_ABORTED");
        detail(new IOException("read failed: ECONNRESET (Connection reset by peer)"), "CONNECTION_RESET");
        detail(new IOException("read failed: ETIMEDOUT (Connection timed out)"), "TIMEOUT");
        detail(new IOException("read failed: ENETUNREACH (Network is unreachable)"), "NETWORK_UNREACHABLE");
        detail(new IOException("wrapper", new java.nio.channels.ClosedByInterruptException()), "CHANNEL_INTERRUPTED");
        detail(new IOException("wrapper", new java.nio.channels.AsynchronousCloseException()), "CHANNEL_ASYNC_CLOSED");
        detail(new java.nio.channels.ClosedChannelException(), "CHANNEL_CLOSED");
        detail(new IOException("private endpoint: Connection reset by peer"), "UNKNOWN");
        IOException deep = new IOException("connection reset");
        for (int i = 0; i < 8; i++) deep = new IOException("wrapper", deep);
        detail(deep, "UNKNOWN");
    }

    @Test public void exactMessageAliasesAndTypedPrecedenceArePreserved() {
        detail(new IOException("SOCKET CLOSED"), "SOCKET_CLOSED");
        detail(new IOException("socket is closed"), "SOCKET_CLOSED");
        detail(new IOException("connection reset"), "CONNECTION_RESET");
        detail(new IOException("write failed: EPIPE (Broken pipe)"), "BROKEN_PIPE");
        detail(new IOException("connection timed out"), "TIMEOUT");
        detail(new IOException("network is unreachable"), "NETWORK_UNREACHABLE");
        detail(new IOException(), "UNKNOWN");
        detail(new EOFException("connection reset"), "END_OF_STREAM");
        detail(new SocketTimeoutException("broken pipe"), "TIMEOUT");
        IOException deep = new IOException("connection reset");
        for (int i = 0; i < 7; i++) deep = new IOException("wrapper", deep);
        detail(deep, "CONNECTION_RESET");
    }

    @Test public void preservesRequestedCloseAndProtocolAttribution() {
        TransportCloseDiagnostics.record(observer, progress, null, TransportCloseReason.USER_DISCONNECT,
                TransportCloseReason.USER_DISCONNECT);
        assertEquals(TransportCloseReason.USER_DISCONNECT, lastClose.requested());
        assertEquals("NONE", lastClose.detail());
        assertNull(lastClose.code());
        assertEquals(TransportCloseReason.AUTHENTICATION,
                TransportCloseDiagnostics.protocolFailure(new BusinessException(Code.AUTH_REJECTED)));
        assertEquals(TransportCloseReason.PROTOCOL,
                TransportCloseDiagnostics.protocolFailure(new BusinessException(Code.PROTOCOL_ERROR)));
        assertEquals(TransportCloseReason.UNKNOWN,
                TransportCloseDiagnostics.protocolFailure(new BusinessException(Code.INTERNAL_ERROR)));
    }

    private void detail(IOException error, String expected) {
        TransportCloseDiagnostics.record(observer, progress, new BusinessException(Code.CONNECTION_FAILED, error),
                TransportCloseReason.WRITER_IO, TransportCloseReason.UNKNOWN);
        assertEquals(expected, lastClose.detail());
        assertEquals(TransportCloseReason.WRITER_IO, lastClose.reason());
    }
}
