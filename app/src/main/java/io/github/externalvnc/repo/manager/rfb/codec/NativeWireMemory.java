package io.github.externalvnc.repo.manager.rfb.codec;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Exclusive reader scratch; no direct buffer escapes the synchronous wire session. */
final class NativeWireMemory implements AutoCloseable {
    private ByteBuffer memory;

    NativeWireMemory(int bytes) {
        memory = nativeAllocate(bytes);
        if (memory == null) throw new IllegalStateException("Native wire scratch allocation failed");
        memory.order(ByteOrder.LITTLE_ENDIAN);
    }

    ByteBuffer buffer() {
        if (memory == null) throw new IllegalStateException("Wire scratch closed");
        return memory;
    }

    @Override public void close() {
        ByteBuffer previous = memory;
        memory = null;
        if (previous != null) nativeFree(previous);
    }

    private static native ByteBuffer nativeAllocate(int bytes);
    private static native void nativeFree(ByteBuffer memory);
}
