package io.github.externalvnc.repo.manager.rfb.codec;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public class TileWritesTest {
    @Test public void clipsBothEdgesAndKeepsRunsInsideTheirRow() {
        long[] scratch = {0b111011_111L, -1L};
        TileWrites writes = new TileWrites(7, 10, 19, 19, scratch);
        scratch[0] = 0;
        List<DecodeResult.DirtyRect> runs = new ArrayList<>();
        writes.forEachRun((x, y, w, h) -> runs.add(new DecodeResult.DirtyRect(x, y, w, h)));
        assertEquals(List.of(new DecodeResult.DirtyRect(7, 10, 19, 8),
                new DecodeResult.DirtyRect(7, 18, 16, 8),
                new DecodeResult.DirtyRect(7, 26, 19, 3)), runs);

        var empty = new TileWrites(0, 0, 1, 1, new long[] {0});
        runs.clear();
        empty.forEachRun((x, y, w, h) -> runs.add(new DecodeResult.DirtyRect(x, y, w, h)));
        assertTrue(runs.isEmpty());
    }
}
