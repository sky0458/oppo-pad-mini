import io.github.externalvnc.repo.manager.rfb.codec.ard.mvs.MvsIdct;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.StringJoiner;

public final class MvsIdctDifferential {
    private static String line(int[] values) {
        var joiner = new StringJoiner(" ");
        for (int value : values) joiner.add(Integer.toString(value));
        return joiner.toString();
    }

    public static void main(String[] args) throws Exception {
        var decoder = new MvsIdct();
        var random = new Random(0x184);
        int[] output = new int[64];
        try (var inputs = Files.newBufferedWriter(Path.of(args[0]));
             var expected = Files.newBufferedWriter(Path.of(args[1]))) {
            for (int i = 0; i < 4096; i++) {
                int[] block = new int[64];
                switch (i % 4) {
                    case 0 -> block[0] = random.nextInt();
                    case 1 -> {
                        for (int j = 0; j < 8; j++)
                            block[random.nextInt(64)] = random.nextInt(8193) - 4096;
                    }
                    case 2 -> {
                        for (int j = 0; j < 64; j++) block[j] = random.nextInt(8193) - 4096;
                    }
                    default -> {
                        for (int j = 0; j < 64; j++) block[j] = random.nextInt();
                    }
                }
                decoder.idct8x8(block, output);
                inputs.write(line(block));
                inputs.newLine();
                expected.write(line(output));
                expected.newLine();
            }
        }
    }
}
