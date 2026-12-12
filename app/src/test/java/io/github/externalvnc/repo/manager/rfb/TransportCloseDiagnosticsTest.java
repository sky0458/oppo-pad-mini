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
import io.github.externalvnc.repo.manager.rfb.codec.NativeSocketIo;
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

    @Test public void preservesNativeReceiveCategoriesWithoutReclassifyingCloseReason() {
        for (var category : NativeSocketIo.FailureReason.values()) {
            var error = new NativeSocketIo.ReceiveFailure(category);
            TransportCloseDiagnostics.record(observer, progress, new BusinessException(Code.CONNECTION_FAILED, error),
                    TransportCloseReason.READER_IO, TransportCloseReason.UNKNOWN);
            assertEquals(category.name(), lastClose.detail());
            assertEquals("ReceiveFailure", lastClose.exceptionType());
            assertEquals(TransportCloseReason.READER_IO, lastClose.reason());
            assertEquals(TransportCloseReason.UNKNOWN, lastClose.requested());
        }
    }

    private void detail(IOException error, String expected) {
        TransportCloseDiagnostics.record(observer, progress, new BusinessException(Code.CONNECTION_FAILED, error),
                TransportCloseReason.WRITER_IO, TransportCloseReason.UNKNOWN);
        assertEquals(expected, lastClose.detail());
        assertEquals(TransportCloseReason.WRITER_IO, lastClose.reason());
    }
}
