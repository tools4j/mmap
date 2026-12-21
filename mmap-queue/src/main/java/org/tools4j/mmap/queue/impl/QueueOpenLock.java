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
package org.tools4j.mmap.queue.impl;

import org.tools4j.mmap.core.internal.Closeables;
import org.tools4j.mmap.core.internal.LockFile;

import java.io.File;
import java.io.IOException;

import static java.util.Objects.requireNonNull;

/**
 * The open lock of a queue, a whole-file lock on the empty open lock file of the queue: held exclusively while the
 * queue is created or opened for writing, and while {@link QueueAdminImpl} changes the queue, and shared while the
 * layout is read from the meta file, so that the meta file holds data only. Held only for the time of these steps;
 * closing releases the lock and closes the file.
 */
final class QueueOpenLock implements AutoCloseable {
    private final File file;
    private final LockFile lock;

    private QueueOpenLock(final File file, final LockFile lock) {
        this.file = requireNonNull(file);
        this.lock = requireNonNull(lock);
    }

    /**
     * Locks the open lock file exclusively, creating it if it does not exist, waiting until the lock is available.
     *
     * @param file the open lock file
     * @return the lock, held until closed
     * @throws IllegalStateException if the file cannot be opened or locked in time
     */
    static QueueOpenLock lockExclusively(final File file) {
        return lock(file, false);
    }

    /**
     * Locks the existing open lock file shared, waiting until the lock is available; needs read access only.
     *
     * @param file the open lock file
     * @return the lock, held until closed
     * @throws IllegalStateException if the file does not exist, or cannot be opened or locked in time
     */
    static QueueOpenLock lockShared(final File file) {
        if (!file.isFile()) {
            throw new IllegalStateException("Queue open lock file is missing: " + file);
        }
        return lock(file, true);
    }

    private static QueueOpenLock lock(final File file, final boolean shared) {
        final LockFile lock;
        try {
            lock = shared ? LockFile.openReadOnly(file) : LockFile.openReadWrite(file);
        } catch (final IOException e) {
            throw new IllegalStateException("Opening queue open lock file " + file + " failed: " + e, e);
        }
        try {
            final boolean locked = shared ? lock.tryLockShared(LockFile.DEFAULT_MAX_WAIT_MILLIS) :
                    lock.tryLock(LockFile.DEFAULT_MAX_WAIT_MILLIS);
            if (!locked) {
                throw new IllegalStateException("Timeout after " + LockFile.DEFAULT_MAX_WAIT_MILLIS + " ms while " +
                        "waiting for the queue open lock " + file + ": another process holds it while it opens, " +
                        "creates or changes the queue, or a host that crashed left a stale lock on a network file " +
                        "system; " + QueueLocks.breakLocksAdvice(file.getParentFile()));
            }
        } catch (final Throwable t) {
            Closeables.closeOnFailure(lock, t);
            throw t;
        }
        return new QueueOpenLock(file, lock);
    }

    /**
     * Releases the lock and closes the file.
     *
     * @throws IllegalStateException if releasing the lock or closing the file fails
     */
    @Override
    public void close() {
        lock.unlock();
        try {
            lock.close();
        } catch (final IOException e) {
            throw new IllegalStateException("Closing queue open lock file " + file + " failed: " + e, e);
        }
    }

    @Override
    public String toString() {
        return "QueueOpenLock:file=" + file;
    }
}
