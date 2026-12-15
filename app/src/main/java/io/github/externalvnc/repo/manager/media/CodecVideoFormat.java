package io.github.externalvnc.repo.manager.media;

import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;

/** Static admission checks for a named hardware decoder and its negotiated visible geometry. */
final class CodecVideoFormat {
    private CodecVideoFormat() { }

    static boolean qualifies(String name, MediaFormat format) {
        String mime = format.getString(MediaFormat.KEY_MIME);
        if (!MediaFormat.MIMETYPE_VIDEO_AVC.equals(mime) && !MediaFormat.MIMETYPE_VIDEO_HEVC.equals(mime))
            return false;
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (info.getName().equals(name) && !info.isEncoder() && confirmedHardware(info))
                return info.getCapabilitiesForType(mime).isFormatSupported(format);
        }
        return false;
    }

    private static boolean confirmedHardware(MediaCodecInfo info) {
        if (Build.VERSION.SDK_INT >= 29) return info.isHardwareAccelerated() && !info.isSoftwareOnly();
        // Older platform APIs cannot distinguish vendor software from hardware reliably.
        return false;
    }

    static boolean hasExpectedVisibleSize(MediaFormat format, int width, int height) {
        return visibleExtent(format, MediaFormat.KEY_WIDTH, "crop-left", "crop-right") == width
                && visibleExtent(format, MediaFormat.KEY_HEIGHT, "crop-top", "crop-bottom") == height;
    }

    private static int visibleExtent(MediaFormat format, String sizeKey, String startKey, String endKey) {
        int size = format.getInteger(sizeKey);
        boolean hasStart = format.containsKey(startKey), hasEnd = format.containsKey(endKey);
        if (!(hasStart || hasEnd)) return size;
        if (!(hasStart && hasEnd)) return -1;
        int start = format.getInteger(startKey), end = format.getInteger(endKey);
        return start >= 0 && end >= start && end < size ? end - start + 1 : -1;
    }
}
