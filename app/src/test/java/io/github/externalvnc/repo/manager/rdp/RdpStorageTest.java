package io.github.externalvnc.repo.manager.rdp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;
import java.io.File;
import java.nio.file.Files;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class RdpStorageTest {
    @Rule public final TemporaryFolder files = new TemporaryFolder();

    @Test public void aMissingOldDirectoryIsCreatedAndReusedWithoutMigratingOtherData() throws Exception {
        File parent = files.newFolder("no-backup");
        File sibling = new File(parent, "unrelated");
        assertTrue(sibling.createNewFile());
        File runtime = new File(parent, "rdp-runtime");
        assertFalse(runtime.exists());
        assertEquals(runtime.getAbsolutePath(), RdpStorage.initialize(parent));
        assertEquals(runtime.getAbsolutePath(), RdpStorage.initialize(parent));
        assertTrue(runtime.isDirectory());
        assertTrue(sibling.isFile());
        assertEquals(0, runtime.list().length);
    }

    @Test public void aNonDirectoryOrLinkIsRejectedInsteadOfWritingOutsideThePrivateRdpDirectory() throws Exception {
        File parent = files.newFolder("existing");
        File runtime = new File(parent, "rdp-runtime");
        assertTrue(runtime.createNewFile());
        assertUnavailable(parent);
        assertTrue(runtime.delete());
        File other = files.newFolder("not-rdp");
        Files.createSymbolicLink(runtime.toPath(), other.toPath());
        assertUnavailable(parent);
        assertEquals(0, other.list().length);
        assertUnavailable(null);
    }

    private static void assertUnavailable(File parent) {
        assertEquals(Code.RDP_UNAVAILABLE, assertThrows(BusinessException.class, () -> RdpStorage.initialize(parent)).code());
    }
}
