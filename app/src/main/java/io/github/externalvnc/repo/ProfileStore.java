package io.github.externalvnc.repo;

import java.util.List;
import io.github.externalvnc.common.ConnectionProfile;

public interface ProfileStore {
    List<ConnectionProfile> list();
    ConnectionProfile find(String id);
    String defaultId();
    void upsert(ConnectionProfile profile);
    void makeDefault(String id);
    void remove(String id);
}
