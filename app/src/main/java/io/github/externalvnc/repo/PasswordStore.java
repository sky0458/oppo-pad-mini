package io.github.externalvnc.repo;

import java.security.GeneralSecurityException;

public interface PasswordStore {
    boolean hasSavedPassword(String id);
    String load(String id) throws GeneralSecurityException;
    void save(String id, String password) throws GeneralSecurityException;
    void remove(String id);
}
