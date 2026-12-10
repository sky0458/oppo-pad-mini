package io.github.externalvnc.fixture;

import java.io.DataInputStream;
import java.math.BigInteger;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;
import io.github.externalvnc.repo.manager.rfb.RfbClient;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/** A static 8x4 RGB565 desktop with optional 4x4 displays. Pixels are sent on full repaints. */
public final class LoopbackDesktop implements AutoCloseable {
    // RFC 2409 1024-bit MODP group for a loopback Apple authentication exchange.
    private static final BigInteger PRIME = new BigInteger(
            "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD1" +
            "29024E088A67CC74020BBEA63B139B22514A08798E3404DD" +
            "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245" +
            "E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED" +
            "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE65381" +
            "FFFFFFFFFFFFFFFF", 16);

    private enum Layout { NONE, EXTENDED, APPLE }
    public enum PixelCodec { RAW, ZLIB, ZRLE, ARD_THOUSANDS, ARD_MVS }

    public static final int FIRST_DISPLAY = 101;
    public static final int SECOND_DISPLAY = 202;

    private final String username, password;
    private final boolean appleServer;
    private volatile Layout layout = Layout.NONE;
    private volatile boolean partialCombinedFrames;
    private volatile boolean combinedDisplayEntries;
    private volatile PixelCodec pixelCodec = PixelCodec.RAW;
    private volatile int pixelOffset;
    private volatile boolean holdGreeting;
    private final ServerSocket server;
    private final ExecutorService workers = Executors.newCachedThreadPool();
    private final List<Socket> clients = new CopyOnWriteArrayList<>();
    private final AtomicReference<Throwable> error = new AtomicReference<>();
    public final AtomicInteger authentications = new AtomicInteger(), repaints = new AtomicInteger();
    public final AtomicInteger subscriptions = new AtomicInteger();
    public final List<String> input = new CopyOnWriteArrayList<>();
    public final List<Integer> displaySelections = new CopyOnWriteArrayList<>();
    public final List<int[]> advertisedEncodings = new CopyOnWriteArrayList<>();
    public final CountDownLatch greetingHeld = new CountDownLatch(1), greetingCancelled = new CountDownLatch(1);
    public final CountDownLatch disconnected = new CountDownLatch(1);

    public LoopbackDesktop() throws IOException { this(null, null); }

    public LoopbackDesktop(String username, String password) throws IOException {
        this(username, password, false);
    }

    public static LoopbackDesktop appleServer() throws IOException {
        return new LoopbackDesktop(null, null, true);
    }

    public static LoopbackDesktop appleServer(String username, String password) throws IOException {
        return new LoopbackDesktop(username, password, true);
    }

    private LoopbackDesktop(String username, String password, boolean appleServer) throws IOException {
        this.username = username;
        this.password = password;
        this.appleServer = appleServer;
        server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"));
        workers.submit(() -> {
            try {
                while (!server.isClosed()) {
                    Socket client = server.accept();
                    clients.add(client);
                    workers.submit(() -> serve(client));
                }
            } catch (IOException problem) {
                if (!server.isClosed()) error.compareAndSet(null, problem);
            }
        });
    }

    public int port() { return server.getLocalPort(); }

    public void advertiseExtendedLayout() { layout = Layout.EXTENDED; }
    public void advertiseAppleLayout() { layout = Layout.APPLE; }
    public void advertiseCombinedDisplayEntries() { combinedDisplayEntries = true; }
    public void sendPartialCombinedFrames() { partialCombinedFrames = true; }
    public void usePixelCodec(PixelCodec codec) { pixelCodec = codec; }
    public void changePixels() { pixelOffset = 1; }

    public void holdFutureGreetings() { holdGreeting = true; }

    public void dropClients() throws IOException {
        for (Socket client : clients) client.close();
    }

    private void serve(Socket socket) {
        try (Socket client = socket) {
            client.setSoTimeout(15000);
            DataInputStream in = new DataInputStream(client.getInputStream());
            DataOutputStream out = new DataOutputStream(client.getOutputStream());
            if (holdGreeting) {
                greetingHeld.countDown();
                assertEquals(-1, in.read());
                greetingCancelled.countDown();
                return;
            }
            out.write((appleServer ? "RFB 003.889\n" : "RFB 003.008\n").getBytes(StandardCharsets.US_ASCII));
            in.readFully(new byte[12]);
            int securityType = password == null ? 1 : username == null ? 2 : 30;
            out.write(new byte[]{1, (byte) securityType});
            int selected = in.read();
            if (selected == -1) return; // Credential prompts can close before a security type is selected.
            assertEquals(securityType, selected);
            boolean accepted = switch (securityType) {
                case 2 -> checkVncPassword(in, out);
                case 30 -> checkMacAccount(in, out);
                default -> true;
            };
            out.writeInt(accepted ? 0 : 1);
            if (!accepted) {
                out.writeInt(0);
                return;
            }
            assertEquals(1, in.readUnsignedByte());
            authentications.incrementAndGet();
            out.writeShort(8);
            out.writeShort(4);
            out.write(new byte[16]);
            out.writeInt(3);
            out.writeBytes("Mac");
            in.readFully(new byte[20]);
            assertEquals(2, in.readUnsignedByte());
            in.readUnsignedByte();
            int encCount = in.readUnsignedShort();
            int[] encs = new int[encCount];
            for (int i = 0; i < encCount; i++) encs[i] = in.readInt();
            advertisedEncodings.add(encs);
            java.util.zip.Deflater zlibDeflater = new java.util.zip.Deflater(java.util.zip.Deflater.BEST_SPEED);
            java.util.zip.Deflater zrleDeflater = new java.util.zip.Deflater(java.util.zip.Deflater.BEST_SPEED);
            java.util.zip.Deflater ardDeflater = new java.util.zip.Deflater(java.util.zip.Deflater.BEST_SPEED);
            try {
                int selectedDisplay = 0;
                for (int type; (type = in.read()) != -1;) {
                    switch (type) {
                        case 3:
                            boolean incremental = in.readBoolean();
                            in.readFully(new byte[8]);
                            if (!incremental) {
                                repaints.incrementAndGet();
                                sendFrame(out, selectedDisplay, zlibDeflater, zrleDeflater, ardDeflater);
                            }
                            break;
                        case 4:
                            int down = in.readUnsignedByte();
                            assertEquals(0, in.readUnsignedShort());
                            input.add("key " + in.readInt() + " " + down);
                            break;
                        case 5:
                            int buttons = in.readUnsignedByte();
                            input.add("pointer " + buttons + " " + in.readUnsignedShort() + " " + in.readUnsignedShort());
                            break;
                        case 0x09:
                            subscriptions.incrementAndGet();
                            assertTrue(appleServer);
                            assertEquals(0, in.readUnsignedByte());
                            assertEquals(1, in.readUnsignedShort());
                            assertEquals(0, in.readInt());
                            assertEquals(0, in.readInt());
                            assertTrue(in.readUnsignedShort() > 0);
                            assertEquals(4, in.readUnsignedShort());
                            break;
                        case 10:
                            assertEquals(30, securityType);
                            assertEquals(0, in.readUnsignedByte());
                            assertEquals(0, in.readUnsignedByte());
                            assertEquals(1, in.readUnsignedByte());
                            break;
                        case 0x0d:
                            assertTrue(appleServer);
                            boolean all = in.readBoolean();
                            assertEquals(0, in.readUnsignedShort());
                            selectedDisplay = in.readInt();
                            assertTrue(all ? selectedDisplay == 0
                                    : selectedDisplay == FIRST_DISPLAY || selectedDisplay == SECOND_DISPLAY);
                            displaySelections.add(selectedDisplay);
                            break;
                        default: fail("Unexpected client message " + type);
                    }
                }
            } finally {
                zlibDeflater.end();
                zrleDeflater.end();
                ardDeflater.end();
            }
        } catch (EOFException | SocketException problem) {
            if (!server.isClosed() && !socket.isClosed()) error.compareAndSet(null, problem);
        } catch (Throwable problem) {
            error.compareAndSet(null, problem);
        } finally {
            clients.remove(socket);
            disconnected.countDown();
        }
    }

    private void sendFrame(DataOutputStream out, int selectedDisplay,
                           java.util.zip.Deflater zlibDeflater,
                           java.util.zip.Deflater zrleDeflater,
                           java.util.zip.Deflater ardDeflater) throws IOException {
        Layout current = layout;
        int width = selectedDisplay == 0 ? 8 : 4;
        out.writeByte(0);
        out.writeByte(0);
        out.writeShort(current == Layout.NONE ? 1 : 2);
        if (current == Layout.EXTENDED) {
            rectangle(out, width, -308);
            out.writeInt(2 << 24); // Screen count and padding.
            extendedScreen(out, FIRST_DISPLAY, 4);
            extendedScreen(out, SECOND_DISPLAY, 0);
        } else if (current == Layout.APPLE) {
            int count = combinedDisplayEntries ? 4 : 2;
            rectangle(out, width, 1105);
            out.writeShort(20 + count * 56);
            out.writeShort(1);
            out.writeInt(0);
            out.writeShort(width);
            out.writeShort(4);
            out.writeInt(selectedDisplay == 0 ? -1 : selectedDisplay);
            out.writeInt(0);
            out.writeShort(count);
            if (count == 4) {
                appleScreen(out, -1, 0, 8, false);
                appleScreen(out, 0, 0, 8, false);
            }
            appleScreen(out, FIRST_DISPLAY, 4, 4, false);
            appleScreen(out, SECOND_DISPLAY, 0, 4, true);
            if (selectedDisplay == 0 && partialCombinedFrames) width = 4;
        }
        int offset = pixelOffset;
        PixelCodec codec = pixelCodec;
        if (codec == PixelCodec.RAW) {
            rectangle(out, width, 0);
            for (int pixel = 0; pixel < width * 4; pixel++) {
                out.writeByte((pixel + offset) & 31);
                out.writeByte(0xf8);
            }
        } else if (codec == PixelCodec.ZLIB) {
            rectangle(out, width, 6);
            byte[] raw = new byte[width * 4 * 2];
            for (int pixel = 0; pixel < width * 4; pixel++) {
                raw[pixel * 2] = (byte) ((pixel + offset) & 31);
                raw[pixel * 2 + 1] = (byte) 0xf8;
            }
            writeCompressed(out, zlibDeflater, raw);
        } else if (codec == PixelCodec.ZRLE) {
            rectangle(out, width, 16);
            // Single raw tile (sub=0) containing RGB565 CPIXELs matching RAW exactly.
            byte[] tile = new byte[1 + width * 4 * 2];
            tile[0] = 0;
            for (int pixel = 0; pixel < width * 4; pixel++) {
                tile[1 + pixel * 2] = (byte) ((pixel + offset) & 31);
                tile[1 + pixel * 2 + 1] = (byte) 0xf8;
            }
            writeCompressed(out, zrleDeflater, tile);
        } else if (codec == PixelCodec.ARD_MVS) {
            rectangle(out, width, 1011);
            // header: 0 | 101 | 0 | 'm'(01101101) => 0x53, 0x68
            // body: 000 | 00 | 00 | 11100101 | 0010 | 'm'(01101101) => 0x01, 0xca, 0x4d, 0xa0
            byte[] header = new byte[]{0x53, 0x68};
            byte[] body = new byte[]{0x01, (byte) 0xca, 0x4d, (byte) 0xa0};
            int bodyOffset = 6 + header.length;
            byte[] mvs = new byte[bodyOffset + body.length];
            mvs[0] = 0x00;
            mvs[1] = 15;
            mvs[2] = 25;
            mvs[5] = (byte) bodyOffset;
            System.arraycopy(header, 0, mvs, 6, header.length);
            System.arraycopy(body, 0, mvs, bodyOffset, body.length);
            out.writeInt(mvs.length);
            out.write(mvs);
        } else {
            rectangle(out, width, 1002);
            // RGB555 big-endian: R=31 (0x7c00), G=0, B=(pixel+offset)&31 -> identical ARGB to RGB565 red+blue.
            byte[] rgb555 = new byte[width * 4 * 2];
            for (int pixel = 0; pixel < width * 4; pixel++) {
                int word = 0x7c00 | ((pixel + offset) & 31);
                rgb555[pixel * 2] = (byte) (word >>> 8);
                rgb555[pixel * 2 + 1] = (byte) word;
            }
            writeCompressed(out, ardDeflater, rgb555);
        }
    }

    private static void writeCompressed(DataOutputStream out, java.util.zip.Deflater deflater, byte[] raw)
            throws IOException {
        deflater.setInput(raw);
        byte[] buf = new byte[Math.max(128, raw.length * 2 + 64)];
        int n = deflater.deflate(buf, 0, buf.length, java.util.zip.Deflater.SYNC_FLUSH);
        out.writeInt(n);
        out.write(buf, 0, n);
    }

    private static void rectangle(DataOutputStream out, int width, int encoding) throws IOException {
        out.writeInt(0); // Origin or reason and status.
        out.writeShort(width);
        out.writeShort(4);
        out.writeInt(encoding);
    }

    private static void extendedScreen(DataOutputStream out, int id, int x) throws IOException {
        out.writeInt(id);
        out.writeShort(x);
        out.writeShort(0);
        out.writeShort(4);
        out.writeShort(4);
        out.writeInt(0);
    }

    private static void appleScreen(DataOutputStream out, int id, int x, int width, boolean primary) throws IOException {
        out.writeDouble(1);
        out.writeDouble(1);
        out.writeInt(id);
        for (int geometry = 0; geometry < 2; geometry++) {
            out.writeShort(0);
            out.writeShort(x);
            out.writeShort(4);
            out.writeShort(x + width);
        }
        out.writeInt(primary ? 1 : 0);
        out.write(new byte[16]);
    }

    private boolean checkVncPassword(DataInputStream in, DataOutputStream out) throws Exception {
        byte[] challenge = new byte[16];
        Arrays.fill(challenge, (byte) 0x42);
        out.write(challenge);
        byte[] received = new byte[16];
        in.readFully(received);
        return Arrays.equals(RfbClient.encryptChallenge(challenge, password), received);
    }

    private boolean checkMacAccount(DataInputStream in, DataOutputStream out) throws Exception {
        BigInteger exponent = BigInteger.valueOf(19);
        out.writeShort(2);
        out.writeShort(128);
        out.write(fixedWidth(PRIME));
        out.write(fixedWidth(BigInteger.TWO.modPow(exponent, PRIME)));
        byte[] encrypted = new byte[128], clientPublic = new byte[128];
        in.readFully(encrypted);
        in.readFully(clientPublic);
        byte[] key = MessageDigest.getInstance("MD5").digest(
                fixedWidth(new BigInteger(1, clientPublic).modPow(exponent, PRIME)));
        Cipher cipher = Cipher.getInstance("AES/ECB/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"));
        byte[] fields = cipher.doFinal(encrypted);
        return username.equals(field(fields, 0)) && password.equals(field(fields, 64));
    }

    private static byte[] fixedWidth(BigInteger number) {
        byte[] encoded = number.toByteArray();
        byte[] result = new byte[128];
        int length = Math.min(encoded.length, result.length);
        System.arraycopy(encoded, encoded.length - length, result, result.length - length, length);
        return result;
    }

    private static String field(byte[] data, int start) {
        int end = start;
        while (end < start + 64 && data[end] != 0) end++;
        return new String(data, start, end - start, StandardCharsets.UTF_8);
    }

    @Override public void close() throws Exception {
        server.close();
        for (Socket client : clients) client.close();
        workers.shutdown();
        assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        if (error.get() != null) throw new AssertionError(error.get());
    }
}
