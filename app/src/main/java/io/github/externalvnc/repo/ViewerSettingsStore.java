package io.github.externalvnc.repo;

import io.github.externalvnc.common.ViewerSettings;

public interface ViewerSettingsStore {
    ViewerSettings read(ViewerSettings defaults);
    void save(ViewerSettings settings);
}
