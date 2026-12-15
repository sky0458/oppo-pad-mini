package io.github.externalvnc.repo.manager.rdp;

import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;
import java.io.File;
import java.nio.file.Files;

/** A private, no-backup directory, created only by the RDP transport owner. */
final class RdpStorage {
    private RdpStorage() { }

    static String initialize(File parent) {
        if (parent == null || !parent.isAbsolute() || !parent.isDirectory())
            throw new BusinessException(Code.RDP_UNAVAILABLE);
        var directory = new File(parent, "rdp-runtime");
        if (Files.isSymbolicLink(directory.toPath()) || !directory.isDirectory() && !directory.mkdir() && !directory.isDirectory())
            throw new BusinessException(Code.RDP_UNAVAILABLE);
        return directory.getAbsolutePath();
    }
}
