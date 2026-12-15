package io.github.externalvnc.repo.manager.rfb;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.FramePipelineProgress.InputKind;
import io.github.externalvnc.common.InputDiagnostics;
import io.github.externalvnc.common.InputDiagnostics.Event;
import io.github.externalvnc.common.InputResult;
import io.github.externalvnc.common.SessionMetrics;

final class OutboundScheduler {
    static final int CAPACITY = 128;
    static final int HIGH_WATER = 64;
    private static final int RESERVED = 16;
    static final int WHEEL_BATCH = 8, MAX_PENDING_WHEEL = 512;
    static final long WHEEL_MAX_AGE_NS = TimeUnit.MILLISECONDS.toNanos(160);
    static final long TOUCHPAD_MAX_AGE_NS = TimeUnit.MILLISECONDS.toNanos(80);
    static final long CRITICAL_WAIT_NS = TimeUnit.MILLISECONDS.toNanos(8);
    private static final long MERGE_WINDOW_NS = TimeUnit.MILLISECONDS.toNanos(16);
    enum Kind {
        MOVE, WHEEL, TOUCHPAD_WHEEL, INPUT, INCREMENTAL_REFRESH, CONTROL, CLEANUP;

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
            if (kind == Kind.MOVE) return hover();
            return kind.wheel() && direction == next.direction && x == next.x && y == next.y
                    && next.count <= WHEEL_BATCH - count;
        }

        boolean hover() { return kind == Kind.MOVE && buttons == 0; }

        Work takeWheelBatch() {
            count -= WHEEL_BATCH;
            Work batch = new Work(kind, x, y, buttons, direction, WHEEL_BATCH, meaningful, inputKind, write);
            batch.queuedAt = queuedAt;
            return batch;
        }

        boolean input() { return kind != Kind.CONTROL && kind != Kind.CLEANUP && kind != Kind.INCREMENTAL_REFRESH; }
    }

    private final ArrayDeque<Work> queue = new ArrayDeque<>(CAPACITY);
    private final Executor writer;
    private final Consumer<Work> send;
    private final SessionMetrics metrics;
    private final InputDiagnostics interaction;
    private final FramePipelineProgress pipeline;
    private final LongSupplier clock;
    private boolean running, stopped;
    private int pendingWheel;

    OutboundScheduler(Executor writer, Consumer<Work> send, SessionMetrics metrics, LongSupplier clock) {
        this(writer, send, metrics, null, clock);
    }

    OutboundScheduler(Executor writer, Consumer<Work> send, SessionMetrics metrics,
                      FramePipelineProgress pipeline, LongSupplier clock) {
        this.writer = writer;
        this.send = send;
        this.metrics = metrics;
        interaction = metrics.interaction();
        this.pipeline = pipeline;
        this.clock = clock;
    }

    synchronized InputResult offer(Work next, boolean priority) {
        if (stopped) return InputResult.CLOSED;
        long now = clock.getAsLong();
        if (next.kind.wheel() && next.count > MAX_PENDING_WHEEL - pendingWheel) discardExpired(now);
        Work tail = queue.peekLast();
        boolean merge = coalescible(tail, next, now);
        if (!admit(next, priority, merge)) return reject(next);
        if (merge) return coalesce(tail, next);
        next.queuedAt = now;
        queue.addLast(next);
        recordDepth();
        if (!running) {
            running = true;
            writer.execute(this::drain);
        }
        return InputResult.ACCEPTED;
    }

    private boolean admit(Work next, boolean priority, boolean merge) {
        int limit = next.kind == Kind.CLEANUP ? CAPACITY : priority ? CAPACITY - 1 : CAPACITY - RESERVED;
        if (!merge && queue.size() >= limit && !replaceHover(next, limit)) return false;
        return !next.kind.wheel() || reserveWheel(next);
    }

    private boolean replaceHover(Work next, int limit) {
        if (queue.size() != limit || !(next.kind == Kind.INPUT || next.kind == Kind.CLEANUP
                || next.kind == Kind.MOVE && next.buttons != 0)) return false;
        // Absolute pointer edges carry their own coordinates. Never evict a
        // drag sample, key, button, wheel or control message.
        var pending = queue.iterator();
        boolean removed = false;
        while (!removed && pending.hasNext()) {
            if (pending.next().hover()) {
                pending.remove();
                removed = true;
            }
        }
        if (removed) interaction.count(Event.MOVE_PREEMPTED, 1);
        return removed;
    }

    private static boolean coalescible(Work tail, Work next, long now) {
        return tail != null && tail.merges(next) && now - tail.queuedAt <= MERGE_WINDOW_NS;
    }

    private boolean reserveWheel(Work next) {
        if (next.count <= 0 || next.count > MAX_PENDING_WHEEL - pendingWheel) return false;
        pendingWheel += next.count;
        interaction.count(Event.WHEEL_QUEUED, next.count);
        interaction.pendingWheel(pendingWheel);
        return true;
    }

    private InputResult coalesce(Work tail, Work next) {
        if (next.kind.wheel()) tail.count += next.count;
        else {
            next.queuedAt = tail.queuedAt;
            queue.removeLast();
            queue.addLast(next);
        }
        interaction.count(Event.MERGED, 1);
        return InputResult.COALESCED;
    }

    private InputResult reject(Work work) {
        interaction.count(Event.REJECTED, 1);
        if (work.kind.wheel()) interaction.count(Event.WHEEL_REJECTED, work.count);
        return InputResult.REJECTED;
    }

    synchronized boolean pending() { return !queue.isEmpty(); }

    synchronized void stop() {
        stopped = true;
        if (pendingWheel != 0) consumeWheel(pendingWheel, Event.WHEEL_CANCELLED);
        queue.clear();
        recordDepth();
    }

    /** Only for an input boundary, never a pressure policy. Keep semantic
     * edges in FIFO so the writer's matching release can follow them. */
    synchronized void cancelPointerMotion() {
        if (queue.removeIf(this::cancelMotion)) recordDepth();
    }

    private boolean cancelMotion(Work work) {
        if (work.kind.wheel()) consumeWheel(work.count, Event.WHEEL_CANCELLED);
        else if (work.kind == Kind.MOVE) interaction.count(Event.MOVE_CANCELLED, 1);
        else return false;
        return true;
    }

    synchronized void discardWheel(Kind kind) {
        if (pendingWheel == 0) return;
        if (queue.removeIf(work -> {
            if (!work.kind.wheel() || kind != null && work.kind != kind) return false;
            consumeWheel(work.count, Event.WHEEL_CANCELLED);
            return true;
        })) recordDepth();
    }

    private void discardExpired(long now) {
        if (queue.removeIf(work -> {
            if (!work.kind.wheel() || !expired(work, now)) return false;
            consumeWheel(work.count, Event.WHEEL_EXPIRED);
            return true;
        })) recordDepth();
    }

    private void consumeWheel(int steps, Event event) {
        pendingWheel -= steps;
        interaction.pendingWheel(pendingWheel);
        if (event != null) interaction.count(event, steps);
    }

    private static boolean expired(Work work, long now) {
        long limit = work.kind == Kind.TOUCHPAD_WHEEL ? TOUCHPAD_MAX_AGE_NS : WHEEL_MAX_AGE_NS;
        return now - work.queuedAt >= limit;
    }

    private void drain() {
        while (true) {
            Work next;
            synchronized (this) {
                next = nextWork();
                recordDepth();
                if (next == null) {
                    running = false;
                    return;
                }
            }
            send.accept(next);
        }
    }

    private Work nextWork() {
        Work first = queue.peekFirst();
        while (first != null && first.kind.wheel() && expired(first, clock.getAsLong())) {
            queue.removeFirst();
            consumeWheel(first.count, Event.WHEEL_EXPIRED);
            first = queue.peekFirst();
        }
        if (first == null || !first.kind.wheel()) return queue.pollFirst();
        if (criticalWaiting(clock.getAsLong())) {
            do {
                consumeWheel(queue.removeFirst().count, Event.WHEEL_PREEMPTED);
                first = queue.peekFirst();
            } while (first != null && first.kind.wheel());
            return queue.pollFirst();
        }
        Work batch = first.count > WHEEL_BATCH ? first.takeWheelBatch() : queue.removeFirst();
        consumeWheel(batch.count, null);
        return batch;
    }

    private boolean criticalWaiting(long now) {
        // Cancel stale wheel prefixes without moving keys, buttons or protocol barriers.
        // A routine incremental refresh is not a semantic input barrier; it remains FIFO.
        for (Work work : queue) {
            if (work.kind == Kind.CONTROL) return false;
            if (work.kind == Kind.INPUT || work.kind == Kind.CLEANUP) {
                return now - work.queuedAt >= CRITICAL_WAIT_NS;
            }
        }
        return false;
    }

    private void recordDepth() {
        Work first = queue.peekFirst();
        long oldest = first == null ? 0 : first.queuedAt;
        metrics.inputQueue(queue.size(), oldest);
        if (pipeline != null) pipeline.recordInputQueueState(queue.size(), oldest);
    }
}
