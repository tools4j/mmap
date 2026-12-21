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
 * The writer lock of a queue instance opened for writing, a whole-file lock on the empty writer lock file of the queue:
 * held shared while the instance is open, so that a writer is alive while the lock cannot be taken exclusively. The
 * lock is tested and changed only while the {@linkplain QueueOpenLock open lock} is held exclusively, so that writers
 * open and close one at a time:
 * <ul>
 *     <li>{@link #lock(File)} tries to take it exclusively, which succeeds for the first writer, and takes it shared
 *     otherwise; the first writer prepares the queue, then {@linkplain #share() shares} it;</li>
 *     <li>{@link #unlockAndTryLast()} releases it, then tries to take it exclusively, which succeeds for the last
 *     writer, which ends the term of writing, then {@linkplain #close() closes} it.</li>
 * </ul>
 * A writer ending without closing, for instance in a crash, releases it as its process ends.
 */
final class QueueWriterLock implements AutoCloseable {
    private final File file;
    private final LockFile lock;
    private boolean locked;
    private boolean exclusive;

    private QueueWriterLock(final File file, final LockFile lock, final boolean exclusive) {
        this.file = requireNonNull(file);
        this.lock = requireNonNull(lock);
        this.locked = true;
        this.exclusive = exclusive;
    }

    /**
     * Opens the writer lock file, creating it if it does not exist, and takes the lock exclusively if no writer is
     * alive, else shared; to be invoked while holding the open lock exclusively.
     *
     * @param file the writer lock file
     * @return the lock, exclusive for the first writer, to be closed
     * @throws IllegalStateException if the file cannot be opened or locked, or the lock is held exclusively, which is
     *                               only possible for a stale lock
     */
    static QueueWriterLock lock(final File file) {
        final LockFile lock;
        try {
            lock = LockFile.openReadWrite(file);
        } catch (final IOException e) {
            throw new IllegalStateException("Opening queue writer lock file " + file + " failed: " + e, e);
        }
        try {
            final boolean first = lock.tryLock();
            if (!first && !lock.tryLockShared()) {
                throw new IllegalStateException("Queue writer lock " + file + " is held exclusively, which a " +
                        "process only does while holding the open lock, held by this one: a host that crashed left " +
                        "a stale lock on a network file system; " + QueueLocks.breakLocksAdvice(file.getParentFile()));
            }
            return new QueueWriterLock(file, lock, first);
        } catch (final Throwable t) {
            Closeables.closeOnFailure(lock, t);
            throw t;
        }
    }

    /**
     * Returns true if the lock is held exclusively: by the first writer until it {@linkplain #share() shares} it, or
     * by the last writer after {@link #unlockAndTryLast()}.
     *
     * @return true if held exclusively
     */
    boolean exclusive() {
        return locked && exclusive;
    }

    /**
     * Shares the lock held exclusively by the first writer, once it has prepared the queue, while holding the open
     * lock exclusively; does nothing if the lock is shared already.
     *
     * @throws IllegalStateException if the lock cannot be released or taken shared
     */
    void share() {
        if (exclusive()) {
            lock.unlock();
            locked = false;
            lock.lockShared();
            locked = true;
            exclusive = false;
        }
    }

    /**
     * Releases the shared lock of a closing writer, and tries to take it exclusively, which succeeds if it was the
     * last writer alive; to be invoked while holding the open lock exclusively, and followed by {@link #close()}.
     *
     * @return true if it was the last writer, now holding the lock exclusively
     * @throws IllegalStateException if the lock cannot be released or taken
     */
    boolean unlockAndTryLast() {
        lock.unlock();
        locked = false;
        exclusive = lock.tryLock();
        locked = exclusive;
        return exclusive;
    }

    /**
     * Releases the lock if held, and closes the file.
     *
     * @throws IllegalStateException if releasing the lock or closing the file fails
     */
    @Override
    public void close() {
        if (locked) {
            locked = false;
            lock.unlock();
        }
        try {
            lock.close();
        } catch (final IOException e) {
            throw new IllegalStateException("Closing queue writer lock file " + file + " failed: " + e, e);
        }
    }

    @Override
    public String toString() {
        return "QueueWriterLock:file=" + file + "|locked=" + locked + "|exclusive=" + exclusive;
    }
}
