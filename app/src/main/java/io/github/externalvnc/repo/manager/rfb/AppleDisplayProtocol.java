package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;
import io.github.externalvnc.common.RemoteDisplay;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java parser and wire writer for RFB ExtendedDesktopSize (-308) and Apple Screen Sharing
 * display layout/switching messages (1101, 1105/0x51, 0x0d) extracted from {@link RfbClient} (FR-11).
 */
final class AppleDisplayProtocol {

    record ExtendedDesktopSizePayload(int screenCount, int primaryScreenId, int primaryScreenFlags,
                                      List<RemoteDisplay> displays) { }

    record DisplayInfoPayload(int fbWidth, int fbHeight, List<RemoteDisplay> displays) { }

    record DisplayInfo2Payload(int fbWidth, int fbHeight, long activeDisplayId,
                               List<RemoteDisplay> displays) { }

    private AppleDisplayProtocol() { }

    static ExtendedDesktopSizePayload parseExtendedDesktopSize(DataInputStream in, int status)
            throws IOException {
        int screens = in.readUnsignedByte();
        skip(in, 3);
        if (screens > 16 || (screens == 0 && status == 0)) {
            throw protocolError("Invalid remote screen count", null);
        }
        int primaryId = 0, primaryFlags = 0;
        List<RemoteDisplay> screenLayout = new ArrayList<>();
        for (int screen = 0; screen < screens; screen++) {
            int id = in.readInt();
            int sx = in.readUnsignedShort();
            int sy = in.readUnsignedShort();
            int sw = in.readUnsignedShort();
            int sh = in.readUnsignedShort();
            int flags = in.readInt();
            if (screen == 0) {
                primaryId = id;
                primaryFlags = flags;
            }
            if (sw > 0 && sh > 0) {
                screenLayout.add(new RemoteDisplay(id & 0xffffffffL,
                        sx, sy, sw, sh, screen == 0 || (flags & 1) != 0));
            }
        }
        return new ExtendedDesktopSizePayload(screens, primaryId, primaryFlags, screenLayout);
    }

    static void validateLayout(ExtendedDesktopSizePayload layout, int width, int height) throws IOException {
        if (layout.screenCount() != layout.displays().size())
            throw protocolError("Invalid ExtendedDesktopSize screen", null);
        var seen = new java.util.HashSet<Long>();
        for (RemoteDisplay screen : layout.displays()) {
            if (!seen.add(screen.id) || (long) screen.x + screen.width > width
                    || (long) screen.y + screen.height > height) {
                throw protocolError("Invalid ExtendedDesktopSize layout", null);
            }
        }
    }

    /** Apple's optional DisplayInfo pseudo-rectangle (1101), independent of ExtendedDesktopSize. */
    static DisplayInfoPayload parseDisplayInfo(DataInputStream in) throws IOException {
        int fbWidth = in.readUnsignedShort();
        int fbHeight = in.readUnsignedShort();
        int count = in.readUnsignedShort();
        in.readUnsignedShort(); // flags
        if (count > 16) throw protocolError("Invalid Apple display count " + count, null);
        List<RemoteDisplay> screens = new ArrayList<>();
        for (int n = 0; n < count; n++) {
            long id = in.readInt() & 0xffffffffL;
            int w = in.readUnsignedShort();
            int h = in.readUnsignedShort();
            skip(in, 20); // magic (4) and pixel format (16)
            if (!isCombinedDisplayId(id) && w > 0 && h > 0) {
                screens.add(new RemoteDisplay(id, 0, 0, w, h, screens.isEmpty()));
            }
        }
        return new DisplayInfoPayload(fbWidth, fbHeight, screens);
    }

    /** Apple DisplayInfo2 (1105 rectangle / 0x51 message): size-prefixed payload. */
    static DisplayInfo2Payload parseDisplayInfo2(DataInputStream in, int rectWidth, int rectHeight)
            throws IOException {
        int size = in.readUnsignedShort();
        if (size < 20 || size > 4096) {
            throw protocolError("Invalid Apple display info length=" + size, null);
        }
        byte[] data = new byte[size];
        in.readFully(data);
        ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);
        int fbWidth = buf.getShort(6) & 0xffff;
        int fbHeight = buf.getShort(8) & 0xffff;
        if (rectWidth > 0 && rectHeight > 0) {
            fbWidth = rectWidth;
            fbHeight = rectHeight;
        }
        long activeDisplay = buf.getInt(10) & 0xffffffffL;
        int count = buf.getShort(18) & 0xffff;
        if (count > 16 || size < 20 + count * 56) {
            throw protocolError("Invalid Apple display info layout=" + count, null);
        }
        List<RemoteDisplay> screens = new ArrayList<>();
        for (int n = 0; n < count; n++) {
            int at = 20 + n * 56;
            long id = buf.getInt(at + 16) & 0xffffffffL;
            int top = buf.getShort(at + 28);
            int left = buf.getShort(at + 30);
            int bottom = buf.getShort(at + 32);
            int right = buf.getShort(at + 34);
            boolean primary = (buf.getInt(at + 36) & 1) != 0;
            if (!isCombinedDisplayId(id) && right > left && bottom > top) {
                screens.add(new RemoteDisplay(id, left, top, right - left, bottom - top, primary));
            }
        }
        return new DisplayInfo2Payload(fbWidth, fbHeight, activeDisplay, screens);
    }

    static boolean isCombinedDisplayId(long id) { return id == 0 || id == 0xffffffffL; }

    static boolean equalDisplays(List<RemoteDisplay> oldList, List<RemoteDisplay> nextList) {
        if (oldList.size() != nextList.size()) return false;
        for (int i = 0; i < oldList.size(); i++) {
            RemoteDisplay a = oldList.get(i);
            RemoteDisplay b = nextList.get(i);
            if (a.id != b.id || a.x != b.x || a.y != b.y || a.width != b.width
                    || a.height != b.height || a.primary != b.primary) {
                return false;
            }
        }
        return true;
    }

    static void writeSetDisplay(DataOutputStream output, Long id) throws IOException {
        output.writeByte(0x0d);
        output.writeByte(id == null ? 1 : 0);
        output.writeShort(0);
        output.writeInt(id == null ? 0 : (int) (long) id);
        output.flush();
    }

    static void writeSetDesktopSize(DataOutputStream output, int requestedWidth, int requestedHeight,
                                    int primaryScreenId, int flags) throws IOException {
        output.writeByte(251); // SetDesktopSize
        output.writeByte(0);
        output.writeShort(requestedWidth);
        output.writeShort(requestedHeight);
        output.writeByte(1); // one screen
        output.writeByte(0);
        output.writeInt(primaryScreenId); // server-advertised screen id
        output.writeShort(0);
        output.writeShort(0);
        output.writeShort(requestedWidth);
        output.writeShort(requestedHeight);
        output.writeInt(flags);
        output.flush();
    }

    static void skip(DataInputStream in, int count) throws IOException {
        byte[] buffer = new byte[8192];
        int remaining = count;
        while (remaining > 0) {
            int chunk = Math.min(remaining, buffer.length);
            in.readFully(buffer, 0, chunk);
            remaining -= chunk;
        }
    }

    static BusinessException protocolError(String message, Throwable cause) {
        return new BusinessException(Code.PROTOCOL_ERROR, new IOException(message, cause));
    }
}
