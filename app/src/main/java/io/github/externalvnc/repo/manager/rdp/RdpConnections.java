package io.github.externalvnc.repo.manager.rdp;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.repo.RemoteConnection;
import java.io.File;
import java.util.function.Supplier;

/** Supplies the existing Windows transport without initializing it for another protocol. */
public final class RdpConnections implements RemoteConnection.Factory {
    private final Supplier<File> appPrivateDirectory;

    public RdpConnections(Supplier<File> appPrivateDirectory) { this.appPrivateDirectory = appPrivateDirectory; }

    @Override public RemoteConnection create(ConnectionProfile profile, String user, String password,
                                             AuthMode mode, DesktopEvents events) {
        return new RdpClient(profile, user, password, events, appPrivateDirectory);
    }
}
