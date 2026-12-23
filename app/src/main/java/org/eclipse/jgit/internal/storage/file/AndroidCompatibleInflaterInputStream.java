/*
 * Copyright (C) 2026 RainGit contributors.
 *
 * This file is part of RainGit.
 */
package org.eclipse.jgit.internal.storage.file;

import java.io.IOException;
import java.io.InputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/**
 * Android closes externally supplied Inflater instances from
 * InflaterInputStream.close(). JGit's WindowCursor owns and caches these
 * instances, so this stream closes only its input and leaves inflater release
 * to the JGit owner.
 */
final class AndroidCompatibleInflaterInputStream extends InflaterInputStream {
    private boolean streamClosed;

    AndroidCompatibleInflaterInputStream(InputStream in, Inflater inflater) {
        super(in, inflater);
    }

    AndroidCompatibleInflaterInputStream(InputStream in, Inflater inflater, int size) {
        super(in, inflater, size);
    }

    @Override
    public void close() throws IOException {
        if (!streamClosed) {
            streamClosed = true;
            in.close();
        }
    }

    private void ensureStreamOpen() throws IOException {
        if (streamClosed) {
            throw new IOException("Stream closed");
        }
    }

    @Override
    public int read() throws IOException {
        ensureStreamOpen();
        return super.read();
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        ensureStreamOpen();
        return super.read(buffer, offset, length);
    }

    @Override
    public int available() throws IOException {
        ensureStreamOpen();
        return super.available();
    }

    @Override
    public long skip(long count) throws IOException {
        ensureStreamOpen();
        return super.skip(count);
    }
}
