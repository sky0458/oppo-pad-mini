package io.github.externalvnc.controller;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import java.util.Arrays;
import java.util.Locale;
import java.util.zip.CRC32;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

/** Host Skia comparison of whole Bitmap uploads and sparse patch uploads at the same output size. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class NativeCanvasRenderingTest {
    private static final int PATCH = 32, UPDATES = 32;
    private static final int BACKGROUND = 0xff203050;

    @Test public void softwareCanvasPreservesPixelsAcrossBulkAndPatchUploads() {
        for (int[] size : new int[][]{{1920, 1080}, {2560, 1440}, {3840, 2160}, {4740, 2160}}) {
            for (int trial = 1; trial <= 5; trial++) {
                boolean patchFirst = trial % 2 == 0;
                long first = sample(size[0], size[1], trial, patchFirst);
                long second = sample(size[0], size[1], trial, !patchFirst);
                assertEquals(first, second);
            }
        }
    }

    private static long sample(int width, int height, int trial, boolean patch) {
        Bitmap image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Bitmap output = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(output);
            assertFalse(canvas.isHardwareAccelerated());
            Rect target = new Rect(0, 0, output.getWidth(), output.getHeight());
            int[] model = new int[width * height];
            int[] changed = new int[PATCH * PATCH];
            Arrays.fill(model, BACKGROUND);
            image.setPixels(model, 0, width, 0, 0, width, height);
            canvas.drawBitmap(image, null, target, null);
            long[] applies = new long[UPDATES], draws = new long[UPDATES];
            for (int update = 0; update < UPDATES; update++) {
                int x = (update * 113) % (width - PATCH), y = (update * 71) % (height - PATCH);
                int color = 0xff000000 | (update * 0x1f53cb & 0x00ffffff);
                Arrays.fill(changed, color);
                for (int row = y; row < y + PATCH; row++)
                    Arrays.fill(model, row * width + x, row * width + x + PATCH, color);
                long start = System.nanoTime();
                if (patch) image.setPixels(changed, 0, PATCH, x, y, PATCH, PATCH);
                else image.setPixels(model, 0, width, 0, 0, width, height);
                long drawing = System.nanoTime();
                canvas.drawBitmap(image, null, target, null);
                applies[update] = drawing - start;
                draws[update] = System.nanoTime() - drawing;
            }
            long checksum = checksum(output);
            System.out.printf(Locale.ROOT, "CANVAS,%d,%d,%d,%s,%.3f,%.3f,%d%n", width, height, trial,
                    patch ? "patch" : "full", percentile(applies) / 1e6, percentile(draws) / 1e6, checksum);
            return checksum;
        } finally {
            image.recycle();
            output.recycle();
        }
    }

    private static long checksum(Bitmap bitmap) {
        int[] row = new int[bitmap.getWidth()];
        CRC32 crc = new CRC32();
        for (int y = 0; y < bitmap.getHeight(); y++) {
            bitmap.getPixels(row, 0, row.length, 0, y, row.length, 1);
            for (int pixel : row) {
                crc.update(pixel >>> 24);
                crc.update(pixel >>> 16);
                crc.update(pixel >>> 8);
                crc.update(pixel);
            }
        }
        return crc.getValue();
    }

    private static long percentile(long[] values) {
        Arrays.sort(values);
        return values[(int) Math.ceil(values.length * .95) - 1];
    }
}
