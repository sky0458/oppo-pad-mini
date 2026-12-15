package io.github.externalvnc.repo.manager.remote;

import io.github.externalvnc.common.AuthMode;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;
import io.github.externalvnc.common.ConnectionProfile;
import io.github.externalvnc.common.DesktopEvents;
import io.github.externalvnc.repo.RemoteConnection;
import java.util.Objects;

/** Selects exactly one wire before opening a socket or giving a backend credentials. */
public final class RemoteConnections implements RemoteConnection.Factory {
    private final RemoteConnection.Factory vnc;
    private final RemoteConnection.Factory rdp;
    private final RemoteConnection.Factory appleHp;

    public RemoteConnections(RemoteConnection.Factory vnc, RemoteConnection.Factory rdp,
                             RemoteConnection.Factory appleHp) {
        this.vnc = Objects.requireNonNull(vnc);
        this.rdp = rdp;
        this.appleHp = appleHp;
    }

    @Override public RemoteConnection create(ConnectionProfile profile, String user, String password,
                                             AuthMode mode, DesktopEvents events) {
        var factory = switch (profile.protocol) {
            case VNC -> vnc;
            case RDP -> required(rdp, Code.RDP_UNAVAILABLE);
            case APPLE_HP -> required(appleHp, Code.APPLE_HP_UNAVAILABLE);
        };
        return factory.create(profile, user, password, mode, events);
    }

    private static RemoteConnection.Factory required(RemoteConnection.Factory factory, Code unavailable) {
        if (factory == null) throw new BusinessException(unavailable);
        return factory;
    }
}
