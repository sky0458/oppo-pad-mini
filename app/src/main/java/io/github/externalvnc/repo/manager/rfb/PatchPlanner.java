package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.PixelCopyStats.Cause;
import io.github.externalvnc.repo.manager.rfb.DamageTiles.Rect;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Selects bounded, disjoint capture patches from exact writes on the canonical surface. */
final class PatchPlanner {
    private static final int MAX_PATCHES = 128;
    // Shared storage charges one allocation; each Bitmap call still carries a fixed copy-equivalent cost.
    private static final int PATCH_COST = 64;

    record Plan(Cause cause, int pixels, List<Rect> rectangles, int candidates) {
        Plan(Cause cause, int pixels, List<Rect> rectangles) { this(cause, pixels, rectangles, 1); }
        long cost() { return pixels + (long) rectangles.size() * PATCH_COST; }
    }

    private final int width, height, framePixels;
    private final Grid vertical, horizontal, grid;

    PatchPlanner(int width, int height) {
        this.width = width;
        this.height = height;
        framePixels = width * height;
        vertical = new Grid(width, height, MAX_PATCHES, 1);
        horizontal = new Grid(width, height, 1, MAX_PATCHES);
        grid = new Grid(width, height, 16, 8);
    }

    Plan plan(DamageTiles writes, int actual) {
        if (dense(actual)) return densePlan(actual);
        Plan exact = exact(writes, actual);
        if (exact != null && exact.rectangles().size() == 1) return exact;
        accumulateGrids(writes);
        return select(exact, bestGrid());
    }

    /**
     * Extend an existing plan without allocation of another pixel array.
     * Merge intersecting rectangles; if the expanded rectangle intersects another
     * retained rectangle, or exceeds the cost/capacity bound, defer to the normal planner.
     */
    static Plan extend(Plan original, Rect growth, int capacity) {
        if (growth == null || original.cause().full()) return null;
        var retained = new ArrayList<Rect>(original.rectangles().size() + 1);
        int pixels = 0;
        Rect expanded = growth;
        for (Rect rect : original.rectangles()) {
            if (intersects(rect, expanded)) expanded = union(rect, expanded);
            else {
                retained.add(rect);
                pixels += rect.pixels();
            }
        }
        if (retained.size() >= MAX_PATCHES) return null;
        for (Rect rect : retained) {
            if (intersects(rect, expanded)) return null;
        }
        pixels += expanded.pixels();
        int extra = Math.min(262_144, Math.max(64, original.pixels() / 4));
        if (pixels > capacity || pixels > original.pixels() + extra) return null;
        retained.add(expanded);
        return new Plan(Cause.CONCURRENT_DAMAGE_EXTENSION, pixels, List.copyOf(retained));
    }

    private static boolean intersects(Rect a, Rect b) {
        return a.x() < b.x() + b.width() && b.x() < a.x() + a.width()
                && a.y() < b.y() + b.height() && b.y() < a.y() + a.height();
    }

    private static Rect union(Rect a, Rect b) {
        int x = Math.min(a.x(), b.x()), y = Math.min(a.y(), b.y());
        return new Rect(x, y, Math.max(a.x() + a.width(), b.x() + b.width()) - x,
                Math.max(a.y() + a.height(), b.y() + b.height()) - y);
    }

    boolean dense(int pixels) { return pixels * 4L >= framePixels * 3L; }

    Plan densePlan(int pixels) { return full(Cause.DAMAGE_COVERAGE_THRESHOLD, pixels, 1); }

    private Grid bestGrid() {
        Grid best = vertical.cost() < grid.cost() ? vertical : grid;
        return horizontal.cost() < best.cost() ? horizontal : best;
    }

    private Plan select(Plan exact, Grid best) {
        long bestCost = best.cost();
        if (exact != null && exact.cost() <= bestCost) {
            if (exact.cost() >= framePixels + PATCH_COST) return full(Cause.DAMAGE_BOUNDING_EXPANSION, exact.pixels(), 4);
            return new Plan(exact.cause(), exact.pixels(), exact.rectangles(), 4);
        }
        int candidates = exact == null ? 3 : 4;
        if (bestCost >= framePixels + PATCH_COST) {
            Cause cause = exact == null ? Cause.PATCH_COUNT_OVERFLOW : Cause.DAMAGE_BOUNDING_EXPANSION;
            return full(cause, best.pixels(), candidates);
        }
        return best.plan(best == grid ? Cause.MERGED_PATCHES : Cause.BANDS, candidates);
    }

    private static Plan full(Cause cause, int pixels, int candidates) { return new Plan(cause, pixels, List.of(), candidates); }

    private Plan exact(DamageTiles writes, int actual) {
        var patches = new ArrayList<Rect>();
        for (int start = writes.next(0); start >= 0; ) {
            int y = start / width, x = start % width;
            int rowStart = y * width;
            int end = writes.endOfRun(start, rowStart + width);
            if (y == 0 || !writes.matchesRun(start - width, end - width, rowStart - width, rowStart)) {
                if (patches.size() == MAX_PATCHES) return null;
                int lines = heightOfRun(writes, start, end, y);
                patches.add(new Rect(x, y, end - start, lines));
            }
            start = nextRun(writes, end, rowStart + width, writes.bandEnd(y));
        }
        return new Plan(Cause.EXACT_PATCHES, actual, patches);
    }

    private int heightOfRun(DamageTiles writes, int start, int end, int y) {
        int row = writes.bandEnd(y);
        while (row < height) {
            int offset = (row - y) * width;
            if (!writes.matchesRun(start + offset, end + offset, row * width, (row + 1) * width)) break;
            row = writes.bandEnd(row);
        }
        return row - y;
    }

    private void accumulateGrids(DamageTiles writes) {
        vertical.clear();
        horizontal.clear();
        grid.clear();
        for (int start = writes.next(0); start >= 0; ) {
            int y = start / width;
            int rowStart = y * width;
            int end = writes.endOfRun(start, rowStart + width);
            int bottom = writes.bandEnd(y);
            vertical.include(start - rowStart, y, end - rowStart, bottom);
            horizontal.include(start - rowStart, y, end - rowStart, bottom);
            grid.include(start - rowStart, y, end - rowStart, bottom);
            start = nextRun(writes, end, rowStart + width, bottom);
        }
    }

    private int nextRun(DamageTiles writes, int end, int rowEnd, int bottom) {
        int next = writes.next(end);
        return next >= rowEnd && next < bottom * width ? writes.next(bottom * width) : next;
    }

    /** Each cell bounds its own writes, so even approximate rectangles never overlap. */
    private static final class Grid {
        private final int stepX, stepY, stride;
        private final int[] edges;

        Grid(int width, int height, int columns, int rows) {
            stepX = step(width, columns);
            stepY = step(height, rows);
            stride = (width + stepX - 1) / stepX;
            edges = new int[4 * stride * ((height + stepY - 1) / stepY)];
        }

        private static int step(int size, int parts) {
            // Keep the common eight-pixel codec tile in the same patch whenever possible.
            return ((size + 8 * parts - 1) / (8 * parts)) * 8;
        }

        void clear() { Arrays.fill(edges, 0); }

        void include(int start, int top, int end, int bottom) {
            for (int y = top; y < bottom; ) {
                int band = y / stepY;
                int last = Math.min(bottom, (band + 1) * stepY);
                for (int x = start; x < end; ) {
                    int column = x / stepX;
                    int right = Math.min(end, (column + 1) * stepX);
                    includeCell(4 * (band * stride + column), x, y, right, last);
                    x = right;
                }
                y = last;
            }
        }

        private void includeCell(int index, int left, int y, int right, int bottom) {
            if (edges[index + 3] == 0) {
                edges[index] = left;
                edges[index + 1] = y;
                edges[index + 2] = right;
            } else {
                edges[index] = Math.min(left, edges[index]);
                edges[index + 2] = Math.max(right, edges[index + 2]);
            }
            edges[index + 3] = bottom;
        }

        long cost() {
            long cost = 0;
            for (int i = 0; i < edges.length; i += 4) {
                if (edges[i + 3] != 0) cost += area(i) + PATCH_COST;
            }
            return cost;
        }

        int pixels() {
            int area = 0;
            for (int i = 0; i < edges.length; i += 4) {
                if (edges[i + 3] != 0) area += area(i);
            }
            return area;
        }

        private int area(int i) { return (edges[i + 2] - edges[i]) * (edges[i + 3] - edges[i + 1]); }

        Plan plan(Cause cause, int candidates) {
            var rectangles = new ArrayList<Rect>();
            int pixels = 0;
            for (int i = 0; i < edges.length; i += 4) {
                if (edges[i + 3] == 0) continue;
                Rect rectangle = new Rect(edges[i], edges[i + 1], edges[i + 2] - edges[i], edges[i + 3] - edges[i + 1]);
                rectangles.add(rectangle);
                pixels += rectangle.pixels();
            }
            return new Plan(cause, pixels, rectangles, candidates);
        }
    }
}
