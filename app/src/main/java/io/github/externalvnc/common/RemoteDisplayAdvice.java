package io.github.externalvnc.common;

/** A manual offer tied to the current transport and trusted layout. */
public record RemoteDisplayAdvice(OperationIdentity.SessionIdentity session, long frameGeneration,
                                  DisplaySelection.Target current, RemoteDisplay target,
                                  int width, int height, boolean restore) {
    public double pixelReductionPercent() {
        long currentPixels = (long) width * height;
        return currentPixels == 0 ? 0 : 100.0 * (currentPixels - (long) target.width * target.height) / currentPixels;
    }
}
