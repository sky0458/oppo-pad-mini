package io.github.externalvnc.repo.manager.rfb.codec.ard.mvs;

import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Random;

/** Deterministic fixtures from the Java reference; native emits identical pixel and entropy results. */
public final class MvsNativeDifferential {
    public static void main(String[] args) throws Exception {
        var random = new Random(190);
        var quant = new MvsQuantizationTables();
        var hex = HexFormat.of();
        try (var input = new PrintWriter(Files.newBufferedWriter(Path.of(args[0])));
             var expected = new PrintWriter(Files.newBufferedWriter(Path.of(args[1])))) {
            for (int i = 0; i < 4096; i++) {
                if (i % 64 == 0) {
                    byte[] packet = new byte[129];
                    random.nextBytes(packet);
                    packet[0] = 2;
                    quant.applyUpdate(packet, packet.length);
                    input.println("Q " + hex.formatHex(packet));
                    expected.println("Q " + quant.generation());
                }
                short[] coeff = new short[192];
                for (int j = 0; j < coeff.length; j++) {
                    if (i % 4 == 0 && j % 64 != 0 || i % 4 == 1 && j % 64 > 5) continue;
                    coeff[j] = (short) (i % 4 == 2 ? random.nextInt(513) - 256 : random.nextInt());
                }
                input.print("R");
                for (short v : coeff) input.print(" " + v);
                input.println();
                int[] pixels = new int[64];
                quant.dequantizeAndRender(coeff, pixels);
                for (int j = 0; j < pixels.length; j++) {
                    if (j != 0) expected.print(" ");
                    expected.print(hex.toHexDigits(pixels[j]));
                }
                expected.println();
            }
            // Every valid 16-bit Huffman prefix; malformed ones are covered by native unit tests.
            for (int i = 0; i < 65536; i++) {
                byte[] bytes = {(byte) (i >>> 8), (byte) i};
                var bs = new MvsBitStream(bytes, 0, 2);
                try {
                    int value = MvsHuffmanDecoder.decodeSymbol(bs);
                    input.println("H " + hex.formatHex(bytes));
                    expected.println("H " + value + " " + bs.remainingBits());
                } catch (io.github.externalvnc.repo.manager.rfb.codec.DecodeException invalid) {
                    // Deliberately not part of the valid-symbol differential.
                }
            }
            for (int i = 0; i < 4096; i++) {
                byte[] bytes = new byte[16];
                random.nextBytes(bytes);
                var bs = new MvsBitStream(bytes, 0, bytes.length);
                int value = MvsRiceDecoder.decodeDCRice(bs);
                input.println("D " + hex.formatHex(bytes));
                expected.println("D " + value + " " + bs.remainingBits());
            }
        }
    }
}
