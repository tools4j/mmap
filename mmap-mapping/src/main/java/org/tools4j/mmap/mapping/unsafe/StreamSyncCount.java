/*
 * The MIT License (MIT)
 *
 * Copyright (c) 2016-2026 tools4j.org (Marco Terzer, Anton Anufriev)
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package org.tools4j.mmap.mapping.unsafe;

import org.tools4j.mmap.core.base.Describable;
import org.tools4j.mmap.core.base.ErrorListener;
import org.tools4j.mmap.core.internal.LockFile;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.Objects.requireNonNull;

/**
 * The {@linkplain LockFile#syncCount() sync count} of a stream of rolling files, all guarded by the lock file of the
 * stream: a handle of the lock file is kept open from the first file opened until closed, so that the count goes on
 * while the files are closed and opened again. Thread-safe.
 */
final class StreamSyncCount {
    private final Describable owner;
    /** The lock file of the stream, null in read-only mode */
    private final File lockFile;
    private final ErrorListener errorListener;
    private final AtomicReference<LockFile> handle = new AtomicReference<>();

    StreamSyncCount(final Describable owner, final File lockFile, final ErrorListener errorListener) {
        this.owner = requireNonNull(owner);
        this.lockFile = lockFile;
        this.errorListener = requireNonNull(errorListener);
    }

    /**
     * Opens the handle unless open already or in read-only mode, invoked before a file of the stream is opened; not
     * once closing.
     *
     * @throws UncheckedIOException if the lock file cannot be created or opened
     */
    void open() {
        if (lockFile == null || handle.getAcquire() != null) {
            return;
        }
        final LockFile opened;
        try {
            opened = LockFile.openReadWrite(lockFile);
        } catch (final IOException e) {
            throw new UncheckedIOException("Failed to open lock file " + lockFile, e);
        }
        if (!handle.compareAndSet(null, opened)) {
            close(opened);
        }
    }

    /** Returns the sync count, zero until opened */
    long get() {
        final LockFile open = handle.getAcquire();
        return open != null ? open.syncCount() : 0;
    }

    /** Closes the handle if open, once no file of the stream is opened any more */
    void close() {
        final LockFile open = handle.getAndSet(null);
        if (open != null) {
            close(open);
        }
    }

    private void close(final LockFile lock) {
        try {
            lock.close();
        } catch (final IOException e) {
            errorListener.onError(owner, "Failed to close lock file", e);
        }
    }
}
