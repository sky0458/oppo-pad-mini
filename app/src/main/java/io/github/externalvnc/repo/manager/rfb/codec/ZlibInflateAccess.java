package io.github.externalvnc.repo.manager.rfb.codec;

import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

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

    record Java(Inflater inflater) implements ZlibInflateAccess {
        @Override public int getRemaining() { return inflater.getRemaining(); }
        @Override public boolean needsInput() { return inflater.needsInput(); }
        @Override public boolean needsDictionary() { return inflater.needsDictionary(); }
        @Override public boolean finished() { return inflater.finished(); }
        @Override public void setInput(byte[] source, int offset, int length) { inflater.setInput(source, offset, length); }
        @Override public int inflate(byte[] dest, int offset, int length) throws DataFormatException {
            return inflater.inflate(dest, offset, length);
        }
        @Override public void close() { inflater.end(); }
    }
}
