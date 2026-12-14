package io.github.externalvnc.common;

/** Persistent gesture bindings for Apple trackpad mode. */
public record TrackpadSettings(TrackpadPinchAction pinch, TrackpadThreeFingerAction threeFinger) {
    public static final TrackpadSettings DEFAULT =
            new TrackpadSettings(TrackpadPinchAction.NONE, TrackpadThreeFingerAction.SPACES);

    public TrackpadSettings {
        if (pinch == null) pinch = TrackpadPinchAction.NONE;
        if (threeFinger == null) threeFinger = TrackpadThreeFingerAction.SPACES;
    }
}
