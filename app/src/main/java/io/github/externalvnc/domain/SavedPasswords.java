package io.github.externalvnc.domain;

import java.security.GeneralSecurityException;
import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;
import io.github.externalvnc.repo.PasswordStore;

public final class SavedPasswords {
    private final PasswordStore store;

    public SavedPasswords(PasswordStore store) { this.store = store; }
    public boolean has(String id) { return store.hasSavedPassword(id); }

    public String forConnection(String id, String entered) {
        if (entered != null) return entered;
        try {
            String stored = store.load(id);
            return stored == null ? "" : stored;
        } catch (GeneralSecurityException | RuntimeException error) {
            throw new BusinessException(Code.CREDENTIAL_READ, error);
        }
    }

    public void update(String id, String entered, boolean remember) {
        try {
            if (!remember) store.remove(id);
            else if (!entered.isEmpty()) store.save(id, entered);
        } catch (GeneralSecurityException | RuntimeException error) {
            throw new BusinessException(Code.CREDENTIAL_WRITE, error);
        }
    }
}
