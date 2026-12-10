package io.github.externalvnc.repo.manager.rfb.codec;

import java.util.zip.DataFormatException;

/** Persistent stream contract used by the same strict compressed-boundary reader. */
interface ZlibInflateAccess extends AutoCloseable {
    int getRemaining();
    boolean needsInput();
    boolean needsDictionary();
    boolean finished();
    void setInput(byte[] source, int offset, int length);
    int inflate(byte[] dest, int offset, int length) throws DataFormatException;
    default int inflate(byte[] dest) throws DataFormatException { return inflate(dest, 0, dest.length); }
    @Override void close();
}
