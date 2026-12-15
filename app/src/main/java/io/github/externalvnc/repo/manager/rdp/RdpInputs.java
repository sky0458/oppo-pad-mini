package io.github.externalvnc.repo.manager.rdp;

import io.github.externalvnc.common.InputResult;
import io.github.externalvnc.repo.manager.rdp.RdpKeys.Packet;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;

/** Nonblocking admission on UI; checked command batches are drained only by the RDP connection owner. */
final class RdpInputs {
    private static final int LIMIT = 384, RESERVED = RdpHeldKeys.MAX_KEYS * 2 + 3;
    private static final long HOVER_WINDOW_NS = 16_000_000L, TOUCH_WHEEL_NS = 80_000_000L;
    private static final int MOVE = 0x0800, DOWN = 0x8000;
    private static final int[] BUTTONS = {0x1000, 0x4000, 0x2000};
    private final ArrayDeque<Batch> queue = new ArrayDeque<>();
    private final RdpHeldKeys heldKeys = new RdpHeldKeys();
    private final LongSupplier clock;
    private final RdpPointerPosition pointer = new RdpPointerPosition();
    private int used, buttons;
    private boolean closing;

    record Batch(List<Packet> packets, boolean hover, boolean motion, boolean wheel, boolean touch, long at, long expires, boolean close) {
        int cost() { return Math.max(1, packets.size()); }
    }

    RdpInputs(LongSupplier clock) { this.clock = clock; }

    synchronized void resetGeometry(int w, int h) { pointer.geometry(w, h); }

    synchronized void bounds(int x, int y, int width, int height) { pointer.bounds(x, y, width, height); }

    synchronized void resetMotion() { pointer.resetMotion(); }

    synchronized int x() { return pointer.x(); }
    synchronized int y() { return pointer.y(); }

    synchronized InputResult move(int x, int y) {
        if (closing) return InputResult.CLOSED;
        return motion(pointer.absolute(x, y));
    }

    synchronized InputResult relative(float dx, float dy) {
        if (closing) return InputResult.CLOSED;
        return motion(pointer.relative(dx, dy));
    }

    private InputResult motion(boolean moved) {
        return moved ? offer(List.of(pointer(MOVE)), buttons == 0, true, 0) : InputResult.IGNORED;
    }

    synchronized InputResult buttons(int next) {
        if (next < 0 || next > 7 || next == buttons) return InputResult.IGNORED;
        InputResult result = offer(buttonEdges(next), false, false, 0);
        if (result.accepted()) buttons = next;
        return result;
    }

    private List<Packet> buttonEdges(int next) {
        var edges = new ArrayList<Packet>(3);
        for (int i = 0; i < BUTTONS.length; i++) {
            int bit = 1 << i;
            if (((buttons ^ next) & bit) != 0) edges.add(pointer(BUTTONS[i] | ((next & bit) != 0 ? DOWN : 0)));
        }
        return edges;
    }

    synchronized InputResult click(int bit) {
        if (!(bit == 1 || bit == 2 || bit == 4) || (buttons & bit) != 0) return InputResult.IGNORED;
        int flag = BUTTONS[Integer.numberOfTrailingZeros(bit)];
        return offer(List.of(pointer(flag | DOWN), pointer(flag)), false, false, 0);
    }

    synchronized InputResult wheel(boolean positive, int steps, boolean touch, boolean horizontal) {
        if (steps <= 0) return InputResult.IGNORED;
        if (steps > 128) return InputResult.REJECTED;
        var packets = new ArrayList<Packet>((steps + 1) / 2);
        int axis = horizontal ? 0x400 : 0x200;
        for (int remaining = steps; remaining > 0; remaining -= 2) {
            int ticks = (positive ? 120 : -120) * Math.min(remaining, 2);
            packets.add(pointer(axis | (ticks & 0x1ff)));
        }
        return offer(packets, false, false, touch ? TOUCH_WHEEL_NS : 160_000_000L);
    }

    synchronized void discardWheels(boolean touch) {
        queue.removeIf(batch -> batch.wheel() && batch.touch() == touch && remove(batch));
    }

    private synchronized boolean remove(Batch batch) {
        used -= batch.cost();
        return true;
    }

    synchronized InputResult key(int sym, boolean down, boolean physical, boolean repeat) {
        var edge = heldKeys.edge(sym, down, physical, repeat);
        if (closing) return InputResult.CLOSED;
        if (edge.remapOnly()) heldKeys.record(sym, down);
        if (edge.disposition() != InputResult.ACCEPTED) return edge.disposition();
        InputResult queued = offer(edge.packets(), false, false, 0);
        if (queued.accepted()) heldKeys.record(sym, down);
        return queued;
    }

    private Packet pointer(int flags) { return new Packet(RdpKeys.POINTER, flags, pointer.x(), pointer.y()); }

    private InputResult offer(List<Packet> packets, boolean hover, boolean motion, long maxAge) {
        if (closing) return InputResult.CLOSED;
        long now = clock.getAsLong();
        Batch next = new Batch(packets, hover, motion, maxAge > 0, maxAge == TOUCH_WHEEL_NS, now, maxAge == 0 ? 0 : now + maxAge, false);
        Batch tail = queue.peekLast();
        if (hover && tail != null && tail.hover() && now - tail.at() <= HOVER_WINDOW_NS) {
            queue.removeLast();
            used -= tail.cost();
            enqueue(next);
            return InputResult.COALESCED;
        }
        if (!hover && maxAge == 0) evictStaleHover(next.cost());
        if (used + next.cost() > LIMIT - RESERVED) return InputResult.REJECTED;
        enqueue(next);
        return InputResult.ACCEPTED;
    }

    private void evictStaleHover(int cost) {
        if (used + cost <= LIMIT - RESERVED) return;
        var candidates = queue.iterator();
        while (candidates.hasNext() && used + cost > LIMIT - RESERVED) {
            Batch batch = candidates.next();
            if (batch.hover()) {
                used -= batch.cost();
                candidates.remove();
            }
        }
    }

    private void enqueue(Batch batch) {
        queue.addLast(batch);
        used += batch.cost();
    }

    private void discardMotion() {
        queue.removeIf(batch -> (batch.wheel() || batch.motion()) && remove(batch));
    }

    synchronized boolean release(boolean end) {
        if (closing) return false;
        discardMotion();
        var releases = new ArrayList<>(buttonEdges(0));
        heldKeys.releases(releases);
        Batch batch = new Batch(releases, false, false, false, false, clock.getAsLong(), 0, end);
        if (used + batch.cost() > LIMIT) return false;
        if (end || !releases.isEmpty()) enqueue(batch);
        heldKeys.clear();
        buttons = 0;
        resetMotion();
        closing = end;
        return true;
    }

    synchronized Batch poll() {
        Batch front;
        while ((front = queue.pollFirst()) != null) {
            used -= front.cost();
            if (front.expires() == 0 || clock.getAsLong() - front.expires() < 0) return front;
        }
        return null;
    }

    synchronized boolean dragging() { return buttons != 0; }

    synchronized int pending() { return used; }
}
