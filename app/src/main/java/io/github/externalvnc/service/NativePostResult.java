package io.github.externalvnc.service;

import io.github.externalvnc.common.PresentOutcome;

/** Result from the worker. The optional UI action owns only status, never a live lease. */
public record NativePostResult(PresentOutcome outcome, Runnable status, NativeGpuPost gpu) {
    public NativePostResult(PresentOutcome outcome, Runnable status) { this(outcome, status, null); }
}
