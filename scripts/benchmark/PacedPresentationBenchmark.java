import io.github.externalvnc.common.QualityMode;
import io.github.externalvnc.common.QualitySettings;

/** Standard RFB loopback with 30 request FPS and a separate 10 FPS presentation cap. */
public final class PacedPresentationBenchmark {
    public static void main(String[] args) throws Exception {
        var quality = new QualitySettings(QualityMode.AUTO, 10, 0, QualitySettings.Color.RGB565, false)
                .withRequestRate(30, 0);
        var sample = RfbLoopbackBenchmark.pacedSample(10, (host, port, ignored, reader, frame, fail) ->
                new LoopbackViewer(host, port, quality, reader, frame, fail));
        if (sample.applied() == 0 || sample.applied() > 41 || sample.requests() < sample.applied() * 2)
            throw new IllegalStateException("Server requests and presentation did not run at independent cadences");
    }
}
