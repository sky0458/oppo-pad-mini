package io.github.externalvnc.repo;

import java.util.List;
import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.RemoteDisplay;
import io.github.externalvnc.common.RefreshReason;

/** One authenticated remote desktop transport. Input submissions are ordered and nonblocking. */
public interface RemoteConnection extends AutoCloseable {
    interface Factory {
        RemoteConnection create(ConnectionProfile profile, String username, String password,
                                AuthMode mode, DesktopEvents events);
    }

    void runBlocking();
    void setFastColor(boolean enabled);
    void setTargetFps(int fps);
    int getFramebufferWidth();
    int getFramebufferHeight();
    int getInteractionWidth();
    int getInteractionHeight();
    List<RemoteDisplay> getRemoteDisplays();
    boolean supportsDisplaySwitch();
    boolean supportsRemoteResize();
    boolean selectAppleDisplay(Long id);
    boolean requestDesktopResize(int width, int height);
    boolean requestFullRefresh();
    default boolean requestRefresh(RefreshReason reason) { return requestFullRefresh(); }
    void setPointerViewport(int x, int y, int width, int height);
    void sendAbsoluteMove(int x, int y);
    void sendRelativeMove(float dx, float dy);
    void setButtons(int mask);
    void click(int button);
    void scrollSteps(boolean up, int count);
    void sendKey(int keysym, boolean pressed);
    void releaseInput();
    void closeAfterInput();
    @Override void close();
}
