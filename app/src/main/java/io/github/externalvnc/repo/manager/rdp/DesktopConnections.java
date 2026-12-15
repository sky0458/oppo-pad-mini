package io.github.externalvnc.repo.manager.rdp;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.common.RemoteProtocol;
import io.github.externalvnc.repo.RemoteConnection;
import java.io.File;
import java.util.function.Supplier;

/** Dispatches a saved protocol before initializing either backend. */
public final class DesktopConnections implements RemoteConnection.Factory {
    private final RemoteConnection.Factory vnc;
    private final boolean rdpEnabled;
    private final Supplier<File> appPrivateDirectory;

    public DesktopConnections(RemoteConnection.Factory vnc, boolean rdpEnabled, Supplier<File> appPrivateDirectory) {
        this.vnc = vnc;
        this.rdpEnabled = rdpEnabled;
        this.appPrivateDirectory = appPrivateDirectory;
    }

    @Override public RemoteConnection create(ConnectionProfile profile, String user, String password,
                                             AuthMode mode, DesktopEvents events) {
        if (profile.protocol != RemoteProtocol.RDP) return vnc.create(profile, user, password, mode, events);
        if (!rdpEnabled) throw new BusinessException(BusinessException.Code.RDP_UNAVAILABLE);
        return new RdpClient(profile, user, password, events, appPrivateDirectory);
    }
}
