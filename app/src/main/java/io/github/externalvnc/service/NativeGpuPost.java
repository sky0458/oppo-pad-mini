package io.github.externalvnc.service;

/** GPU logical completion, not physical scan-out. Rejection may fence an owner
 * from any thread, but must never perform foreign-thread Vulkan operations. */
public record NativeGpuPost(long durationNs, Runnable rejected) { }
