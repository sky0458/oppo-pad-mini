package io.github.externalvnc.repo.manager.rfb;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FramePipelineProgress.InputKind;
import io.github.externalvnc.common.InputResult;
import io.github.externalvnc.common.SessionMetrics;

final class OutboundScheduler {
    static final int CAPACITY = 128;
    static final int HIGH_WATER = 64;
    private static final int RESERVED = 16;
    enum Kind {
        MOVE, WHEEL, TOUCHPAD_WHEEL, INPUT, CONTROL, CLEANUP;

        boolean wheel() { return this == WHEEL || this == TOUCHPAD_WHEEL; }
    }

    @FunctionalInterface interface Write { void run(int count) throws IOException; }

    static final class Work {
        final Kind kind;
        final int x, y, buttons, direction;
        final Write write;
        final boolean meaningful;
        final InputKind inputKind;
        int count;
        long queuedAt;

        Work(Kind kind, int x, int y, int buttons, int direction, int count,
             boolean meaningful, Write write) {
            this(kind, x, y, buttons, direction, count, meaningful,
                    meaningful ? InputKind.KEY : InputKind.NONE, write);
        }

        Work(Kind kind, int x, int y, int buttons, int direction, int count,
             boolean meaningful, InputKind inputKind, Write write) {
            this.kind = kind;
            this.x = x;
            this.y = y;
            this.buttons = buttons;
            this.direction = direction;
            this.count = count;
            this.meaningful = meaningful;
            this.inputKind = inputKind == null ? InputKind.NONE : inputKind;
            this.write = write;
        }

        private boolean merges(Work next) {
            if (kind != next.kind || buttons != next.buttons) return false;
            if (kind == Kind.MOVE) return true;
            return kind.wheel() && direction == next.direction && x == next.x && y == next.y
                    && count + next.count <= 8;
        }

        boolean input() { return kind != Kind.CONTROL && kind != Kind.CLEANUP; }
    }

    private final ArrayDeque<Work> queue = new ArrayDeque<>(CAPACITY);
    private final Executor writer;
    private final Consumer<Work> send;
    private final SessionMetrics metrics;
    private final FramePipelineProgress pipeline;
    private final LongSupplier clock;
    private boolean running, stopped;

    OutboundScheduler(Executor writer, Consumer<Work> send, SessionMetrics metrics, LongSupplier clock) {
        this(writer, send, metrics, null, clock);
    }

    OutboundScheduler(Executor writer, Consumer<Work> send, SessionMetrics metrics,
                      FramePipelineProgress pipeline, LongSupplier clock) {
        this.writer = writer;
        this.send = send;
        this.metrics = metrics;
        this.pipeline = pipeline;
        this.clock = clock;
    }

    synchronized InputResult offer(Work next, boolean priority) {
        if (stopped) return InputResult.CLOSED;
        Work tail = queue.peekLast();
        if (tail != null && tail.merges(next)) {
            if (next.kind.wheel()) tail.count += next.count;
            else {
                next.queuedAt = tail.queuedAt;
                queue.removeLast();
                queue.addLast(next);
            }
            return InputResult.COALESCED;
        }
        int limit = next.kind == Kind.CLEANUP ? CAPACITY : priority ? CAPACITY - 1 : CAPACITY - RESERVED;
        if (queue.size() >= limit) return InputResult.REJECTED;
        next.queuedAt = clock.getAsLong();
        queue.addLast(next);
        recordDepth();
        if (!running) {
            running = true;
            writer.execute(this::drain);
        }
        return InputResult.ACCEPTED;
    }

    synchronized void stop() {
        stopped = true;
        queue.clear();
        recordDepth();
    }

    synchronized void discardTouchpadScroll() {
        if (queue.removeIf(work -> work.kind == Kind.TOUCHPAD_WHEEL)) recordDepth();
    }

    private void drain() {
        while (true) {
            Work next;
            synchronized (this) {
                next = queue.pollFirst();
                recordDepth();
                if (next == null) {
                    running = false;
                    return;
                }
            }
            send.accept(next);
        }
    }

    private void recordDepth() {
        Work first = queue.peekFirst();
        long oldest = first == null ? 0 : first.queuedAt;
        metrics.inputQueue(queue.size(), oldest);
        if (pipeline != null) pipeline.recordInputQueueState(queue.size(), oldest);
    }
}
