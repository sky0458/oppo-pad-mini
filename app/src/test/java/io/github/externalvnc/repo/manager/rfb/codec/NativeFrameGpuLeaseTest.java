package io.github.externalvnc.repo.manager.rfb.codec;

import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class NativeFrameGpuLeaseTest {
    private static NativeFrameSession.Lease lease(long capture) throws Exception {
        Constructor<NativeFrameSession.Lease> constructor =
                NativeFrameSession.Lease.class.getDeclaredConstructor(long.class, long[].class);
        constructor.setAccessible(true);
        return constructor.newInstance(capture, new long[7]);
    }

    @Test public void exclusiveClaimRejectsEveryCpuOperationWithoutCallingNative() throws Exception {
        var held = lease(42);
        assertFalse(held.recordGpuAcknowledgement(42));
        assertEquals(42, held.claimGpuCapture());
        assertEquals(0, held.claimGpuCapture());
        assertEquals(-1, held.apply(ByteBuffer.allocateDirect(16), 4));
        assertEquals(-1, held.applyBitmap(new Object(), 1, 1));
        assertEquals(-1, held.applySurface(new Object(), 0, 0, 1, 1));
        assertEquals(-1, held.applyWindow(null, 0, 0, 1, 1));
        assertFalse(held.recordGpuAcknowledgement(43));
        assertTrue(held.recordGpuAcknowledgement(42));
        assertFalse(held.recordGpuAcknowledgement(42));
    }

    @Test public void priorCpuAttemptAndClosedCaptureCannotBeClaimed() throws Exception {
        var held = lease(42);
        assertEquals(-1, held.apply(null, 4));
        assertEquals(0, held.claimGpuCapture());
        assertFalse(held.recordGpuAcknowledgement(42));
        var closed = lease(0);
        assertEquals(0, closed.claimGpuCapture());
        assertFalse(closed.recordGpuAcknowledgement(0));
        assertFalse(closed.finish(true));
    }
}
