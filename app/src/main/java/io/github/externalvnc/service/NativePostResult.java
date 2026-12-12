package io.github.externalvnc.service;

/** Result from the worker. The optional UI action owns only status, never a live lease. */
public record NativePostResult(long bytes, Runnable status, boolean retryableSurfaceFailure, NativeGpuPost gpu) {
    public NativePostResult(long bytes, Runnable status, boolean retryableSurfaceFailure) {
        this(bytes, status, retryableSurfaceFailure, null);
    }
    public NativePostResult(long bytes, Runnable status) { this(bytes, status, false); }
}
