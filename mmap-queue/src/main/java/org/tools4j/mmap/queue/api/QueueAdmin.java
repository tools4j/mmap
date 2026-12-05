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
package org.tools4j.mmap.queue.api;

import org.tools4j.mmap.core.base.Closeable;
import org.tools4j.mmap.queue.config.QueueLayoutConfig;
import org.tools4j.mmap.queue.impl.QueueAdminImpl;

import java.io.File;

/**
 * Offline administration of an existing queue, for instance to switch its
 * {@linkplain org.tools4j.mmap.queue.config.ChecksumMode checksums} on or off.
 * <p>
 * A queue admin has exclusive access to the queue while it is open: it holds the lock of the queue's meta file, so
 * that opening the queue waits until the admin is closed, and it claims all appender IDs, so that no appender can be
 * created. Opening the admin fails if an appender holds an ID, unless forced, which is meant for IDs held by
 * appenders of processes that crashed without releasing them; closing the admin releases all IDs, also the IDs it
 * forced. Appenders created after the admin is closed use its changes, also in queue instances opened before; the
 * {@linkplain Queue#layout() layout} and readers of such instances keep the previous checksum mode, so close and
 * reopen them, or open them after the change.
 * <p>
 * Validating the checksums needs no admin: readers see complete entries only, also while appenders are running, so
 * an {@link EntryIterator} comparing each entry's {@linkplain EntryHeader#storedChecksum() stored} and
 * {@linkplain EntryHeader#computeChecksum() computed} checksum validates a queue opened read-only.
 * <p>
 * A queue admin is not thread-safe.
 */
public interface QueueAdmin extends Closeable {
    /**
     * Returns the layout of the queue, reflecting the changes of this admin.
     *
     * @return the queue layout
     */
    QueueLayoutConfig layout();

    /**
     * Switches checksums on: computes and stores the checksum of every entry, syncs the payload files to disk and
     * then sets the checksum mode of the layout to {@link org.tools4j.mmap.queue.config.ChecksumMode#ON ON}, so that
     * the queue is consistent if this is interrupted, and calling it again completes it. Does nothing if checksums
     * are on already.
     *
     * @return the number of entries checksummed, zero if checksums were on already
     * @throws IllegalStateException if this admin is closed, or an entry has an invalid length
     */
    long enableChecksums();

    /**
     * Switches checksums off, setting the checksum mode of the layout to
     * {@link org.tools4j.mmap.queue.config.ChecksumMode#OFF OFF}; the checksums stored with existing entries are
     * ignored from then on. Does nothing if checksums are off already.
     *
     * @throws IllegalStateException if this admin is closed
     */
    void disableChecksums();

    /**
     * Opens the admin of the queue stored in the given directory, failing if an appender of the queue is open.
     *
     * @param directory the queue directory
     * @return a new queue admin, to be closed after use
     * @throws IllegalArgumentException if the queue does not exist
     * @throws IllegalStateException    if appender IDs are held, or the queue's meta file cannot be locked in time
     */
    static QueueAdmin open(final File directory) {
        return open(directory, false);
    }

    /**
     * Opens the admin of the queue stored in the given directory.
     *
     * @param directory the queue directory
     * @param force     true to claim appender IDs held by appenders that are known to be no longer running, e.g.
     *                  after a crash; claiming the ID of a running appender corrupts the queue
     * @return a new queue admin, to be closed after use
     * @throws IllegalArgumentException if the queue does not exist
     * @throws IllegalStateException    if appender IDs are held and not forced, or the queue's meta file cannot be
     *                                  locked in time
     */
    static QueueAdmin open(final File directory, final boolean force) {
        return new QueueAdminImpl(directory, force);
    }
}
