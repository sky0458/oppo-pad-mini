package io.github.externalvnc.repo.manager.rfb.codec;

import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/** Package-local borrowed/owned stream adapter; deliberately has no mutable Inflater accessor. */
final class JavaZlibInflateAccess implements ZlibInflateAccess {
    private final Inflater inflater;

    JavaZlibInflateAccess(Inflater inflater) { this.inflater = inflater; }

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
