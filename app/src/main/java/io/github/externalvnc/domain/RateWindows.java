package io.github.externalvnc.domain;

import io.github.externalvnc.domain.AdaptiveFrameRate.Load;
import io.github.externalvnc.domain.AdaptiveFrameRate.Costs;
import io.github.externalvnc.domain.AdaptiveFrameRate.InputDemand;
import io.github.externalvnc.domain.AdaptiveFrameRate.Window;
import java.util.function.ToDoubleFunction;
import java.util.function.ToLongFunction;

/** Keeps three completed, active windows and preserves missing measurement values. */
final class RateWindows {
    private static final int COUNT = 3;
    private final Window[] windows = new Window[COUNT];
    private int size, next;
    private long lastObservedNs = -1;

    boolean full() { return size == COUNT; }
    void clear() { size = next = 0; }

    void observe(Window window) {
        long start = window.startedAtNs();
        if (start >= 0 && start == lastObservedNs) return;
        lastObservedNs = start;
        if (!window.active()) {
            clear();
            return;
        }
        if (size > 0 && !window.comparable(windows[Math.floorMod(next - 1, COUNT)])) clear();
        add(window);
    }

    void add(Window window) {
        windows[next] = window;
        next = (next + 1) % COUNT;
        size = Math.min(size + 1, COUNT);
    }

    Window medianOr(Window fallback) { return full() ? median() : fallback; }

    Window median() {
        int pressure = 0;
        for (Window window : windows) if (window.pressured()) pressure++;
        var load = new Load(time(w -> w.load().copiedBytes()), time(w -> w.load().receivedBytes()),
                rate(w -> w.load().requestFps()), time(w -> w.load().applyWorkNs()));
        return new Window(rate(Window::receiveFps), rate(Window::workFps), time(Window::workPerUpdate),
                time(Window::timeP95Ms), time(Window::queueP95Ms), time(Window::inputP95Ms),
                pressure >= 2, load, time(Window::freshnessMs), time(Window::lockMs), -1, medianCosts());
    }

    private Costs medianCosts() {
        Costs latest = windows[Math.floorMod(next - 1, COUNT)].costs();
        if (latest == Costs.LEGACY) return latest;
        InputDemand input = latest.input();
        for (Window window : windows) {
            if (window.costs().input() != input) input = InputDemand.UNKNOWN;
        }
        return new Costs(latest.driver(), input, cost(Costs::lockMs), cost(Costs::lockMisses),
                cost(Costs::copyMs), cost(Costs::allocationBytes), cost(Costs::amplification),
                cost(Costs::applyMs), cost(Costs::drawMs), cost(Costs::decodeMs), cost(Costs::payloadMs), cost(Costs::inputMs));
    }

    private long cost(ToLongFunction<Costs> value) { return time(window -> value.applyAsLong(window.costs())); }

    private long time(ToLongFunction<Window> value) {
        long a = value.applyAsLong(windows[0]), b = value.applyAsLong(windows[1]), c = value.applyAsLong(windows[2]);
        return Math.min(a, Math.min(b, c)) < 0 ? -1 : Math.max(Math.min(a, b), Math.min(Math.max(a, b), c));
    }

    private float rate(ToDoubleFunction<Window> value) {
        double a = value.applyAsDouble(windows[0]), b = value.applyAsDouble(windows[1]), c = value.applyAsDouble(windows[2]);
        return Math.min(a, Math.min(b, c)) < 0 ? -1 : (float) Math.max(Math.min(a, b), Math.min(Math.max(a, b), c));
    }
}
