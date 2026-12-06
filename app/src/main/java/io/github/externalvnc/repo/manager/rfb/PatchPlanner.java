package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.PixelCopyStats.Cause;
import io.github.externalvnc.repo.manager.rfb.DamageTiles.Rect;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Selects bounded, disjoint capture patches from exact writes on the canonical surface. */
final class PatchPlanner {
    private static final int MAX_PATCHES = 128;
    // A fixed cost represents each array / Bitmap.setPixels call in equivalent pixels.
    private static final int PATCH_COST = 64;

    record Plan(Cause cause, int pixels, List<Rect> rectangles) {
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
        if (actual * 4L >= framePixels * 3L) return full(Cause.DAMAGE_COVERAGE_THRESHOLD, actual);
        Plan exact = exact(writes, actual);
        if (exact != null && exact.rectangles().size() == 1) return exact;
        // Every approximation pays for at least one patch and covers every written pixel.
        accumulateGrids(writes);
        Plan best = cheaper(exact, grid.plan(Cause.MERGED_PATCHES));
        best = cheaper(best, vertical.plan(Cause.BANDS));
        best = cheaper(best, horizontal.plan(Cause.BANDS));
        if (best.cost() >= framePixels + PATCH_COST) {
            Cause cause = exact == null ? Cause.PATCH_COUNT_OVERFLOW : Cause.DAMAGE_BOUNDING_EXPANSION;
            return full(cause, best.pixels());
        }
        return best;
    }

    private static Plan full(Cause cause, int pixels) { return new Plan(cause, pixels, List.of()); }

    private static Plan cheaper(Plan first, Plan second) {
        return first == null || second.cost() < first.cost() ? second : first;
    }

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
            start = writes.next(end);
        }
        return new Plan(Cause.EXACT_PATCHES, actual, patches);
    }

    private int heightOfRun(DamageTiles writes, int start, int end, int y) {
        int lines = 1;
        for (int row = y + 1; row < height; row++) {
            int offset = (row - y) * width;
            if (!writes.matchesRun(start + offset, end + offset, row * width, (row + 1) * width)) break;
            lines++;
        }
        return lines;
    }

    private void accumulateGrids(DamageTiles writes) {
        vertical.clear();
        horizontal.clear();
        grid.clear();
        for (int start = writes.next(0); start >= 0; ) {
            int y = start / width;
            int rowStart = y * width;
            int end = writes.endOfRun(start, rowStart + width);
            vertical.include(start - rowStart, y, end - rowStart);
            horizontal.include(start - rowStart, y, end - rowStart);
            grid.include(start - rowStart, y, end - rowStart);
            start = writes.next(end);
        }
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

        void include(int start, int y, int end) {
            int cellRow = (y / stepY) * stride;
            for (int x = start; x < end; ) {
                int column = x / stepX;
                int right = Math.min(end, (column + 1) * stepX);
                includeCell(4 * (cellRow + column), x, y, right);
                x = right;
            }
        }

        private void includeCell(int index, int left, int y, int right) {
            if (edges[index + 3] == 0) {
                edges[index] = left;
                edges[index + 1] = y;
                edges[index + 2] = right;
            } else {
                edges[index] = Math.min(left, edges[index]);
                edges[index + 2] = Math.max(right, edges[index + 2]);
            }
            edges[index + 3] = y + 1;
        }

        Plan plan(Cause cause) {
            var rectangles = new ArrayList<Rect>();
            int pixels = 0;
            for (int i = 0; i < edges.length; i += 4) {
                if (edges[i + 3] == 0) continue;
                Rect rectangle = new Rect(edges[i], edges[i + 1], edges[i + 2] - edges[i], edges[i + 3] - edges[i + 1]);
                rectangles.add(rectangle);
                pixels += rectangle.pixels();
            }
            return new Plan(cause, pixels, rectangles);
        }
    }
}
