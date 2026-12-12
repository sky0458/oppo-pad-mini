package io.github.externalvnc.repo.manager.rfb.codec;

import static org.junit.Assert.assertEquals;
import org.junit.Test;

public class NativeSocketIoTest {
    @Test public void stableBridgeStatusMapping() {
        var expected = new NativeSocketIo.FailureReason[] {
                NativeSocketIo.FailureReason.NATIVE_RECEIVE_FAILED,
                NativeSocketIo.FailureReason.NATIVE_RECEIVE_INVALID_ARGUMENT,
                NativeSocketIo.FailureReason.NATIVE_RECEIVE_INVALID_FD,
                NativeSocketIo.FailureReason.CONNECTION_RESET,
                NativeSocketIo.FailureReason.TIMEOUT,
                NativeSocketIo.FailureReason.NETWORK_UNREACHABLE,
                NativeSocketIo.FailureReason.CONNECTION_ABORTED,
                NativeSocketIo.FailureReason.NOT_CONNECTED,
                NativeSocketIo.FailureReason.BROKEN_PIPE
        };
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i], NativeSocketIo.failure(-2 - i).reason());
        }
        assertEquals(expected[0], NativeSocketIo.failure(Integer.MIN_VALUE).reason());
    }
}
