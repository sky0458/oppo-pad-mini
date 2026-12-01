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

/** A static 8x4 RGB565 desktop. It sends pixels only when the viewer requests a full repaint. */
public final class LoopbackDesktop implements AutoCloseable {
    // RFC 2409 1024-bit MODP group for a loopback Apple authentication exchange.
    private static final BigInteger PRIME = new BigInteger(
            "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD1" +
            "29024E088A67CC74020BBEA63B139B22514A08798E3404DD" +
            "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245" +
            "E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED" +
            "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE65381" +
            "FFFFFFFFFFFFFFFF", 16);

    private final String username, password;
    private final ServerSocket server;
    private final ExecutorService workers = Executors.newCachedThreadPool();
    private final List<Socket> clients = new CopyOnWriteArrayList<>();
    private final AtomicReference<Throwable> error = new AtomicReference<>();
    public final AtomicInteger authentications = new AtomicInteger(), repaints = new AtomicInteger();
    public final List<String> input = new CopyOnWriteArrayList<>();
    public final CountDownLatch disconnected = new CountDownLatch(1);

    public LoopbackDesktop() throws IOException { this(null, null); }

    public LoopbackDesktop(String username, String password) throws IOException {
        this.username = username;
        this.password = password;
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

    private void serve(Socket socket) {
        try (Socket client = socket) {
            client.setSoTimeout(15000);
            DataInputStream in = new DataInputStream(client.getInputStream());
            DataOutputStream out = new DataOutputStream(client.getOutputStream());
            out.write("RFB 003.008\n".getBytes(StandardCharsets.US_ASCII));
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
            in.readFully(new byte[in.readUnsignedShort() * 4]);
            for (int type; (type = in.read()) != -1;) {
                switch (type) {
                    case 3:
                        boolean incremental = in.readBoolean();
                        in.readFully(new byte[8]);
                        if (!incremental) {
                            repaints.incrementAndGet();
                            out.write(new byte[]{0, 0, 0, 1});
                            out.writeInt(0);
                            out.writeShort(8);
                            out.writeShort(4);
                            out.writeInt(0);
                            for (int pixel = 0; pixel < 32; pixel++) {
                                out.writeByte(pixel);
                                out.writeByte(0xf8);
                            }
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
                    case 10:
                        assertEquals(30, securityType);
                        assertEquals(0, in.readUnsignedByte());
                        assertEquals(0, in.readUnsignedByte());
                        assertEquals(1, in.readUnsignedByte());
                        break;
                    default: fail("Unexpected client message " + type);
                }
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
