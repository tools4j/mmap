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

import org.tools4j.mmap.queue.config.QueueLayoutConfig;
import org.tools4j.mmap.queue.impl.QueueAdminImpl;

import java.io.File;
import java.util.function.LongConsumer;

/**
 * Administration of an existing queue, created with {@link #of(File)}: queue information, checksums and appender IDs,
 * see the sections below, after those applying to all operations.
 *
 * <h2>All operations</h2>
 * <h3>Access</h3>
 * Each operation takes the access it needs only while it runs; a queue admin holds no resources between operations.
 * Operations reading the queue need no exclusive access, and run also while appenders are running: readers see
 * complete entries only, so they see the entries appended so far.
 * <h3 id="exclusive-access">Exclusive access</h3>
 * Operations changing the queue have exclusive access while they run: they hold the lock of the queue's meta file, so
 * that opening the queue waits until they are done, and they claim all appender IDs, so that no appender can be
 * created, releasing them when done. They fail if an appender holds an ID: close all appenders of the queue first, or
 * <a href="#appender-ids">release the IDs</a> of crashed appenders.
 * <h3>Thread safety</h3>
 * A queue admin is thread-safe: it holds no state but the queue directory, and its operations running in several
 * threads exclude each other as they exclude other processes.
 *
 * <h2>Queue information</h2>
 * {@link #layout()} returns the layout of the queue as stored now, and {@link #size()} the number of its entries.
 *
 * <h2>Checksums</h2>
 * {@link #validateChecksums(LongConsumer)} validates the checksums of the entries appended so far, also while
 * appenders are running. {@link #enableChecksums()} and {@link #disableChecksums()} switch checksums on or off, with
 * <a href="#exclusive-access">exclusive access</a>.
 * <p>
 * Appenders read the checksum mode when they are created, so appenders created after a change use the new mode, also
 * in queue instances opened before. The {@linkplain Queue#layout() layout} and the readers of such instances keep the
 * previous mode: close and reopen them, or open them after the change.
 *
 * <h2 id="appender-ids">Appender IDs</h2>
 * An appender of a process that crashed keeps its ID, so that the queue has one appender less, and operations
 * changing the queue fail. {@link #releaseAllAppenderIds()} and {@link #releaseAppenderIds(int...)} release such IDs.
 * Only release the ID of an appender that is no longer running: the next appender acquires the released ID, and two
 * appenders with the same ID corrupt the queue by writing to the same payload file.
 */
public interface QueueAdmin {
    /**
     * Reads the layout of the queue as stored now.
     *
     * @return the queue layout
     * @throws IllegalArgumentException if the queue no longer exists
     */
    QueueLayoutConfig layout();

    /**
     * Returns the number of entries of the queue, those appended so far.
     *
     * @return the number of entries
     * @throws IllegalArgumentException if the queue no longer exists
     */
    long size();

    /**
     * Validates the checksums of the entries appended so far, also while appenders are running: compares the checksum
     * stored with each entry with the checksum computed from the entry as stored now, see
     * {@link EntryHeader#computeChecksum()}, and passes the index of each entry whose checksums differ to the given
     * consumer, in index order.
     *
     * @param invalidEntries receives the index of each invalid entry
     * @return the number of entries validated
     * @throws IllegalArgumentException if the queue no longer exists
     * @throws IllegalStateException    if checksums are off
     */
    long validateChecksums(LongConsumer invalidEntries);

    /**
     * Switches checksums on, with exclusive access: computes and stores the checksum of every entry, syncs the payload
     * files to disk and then sets the checksum mode of the layout to
     * {@link org.tools4j.mmap.queue.config.ChecksumMode#ON ON}, so that the queue is consistent if this is
     * interrupted, and calling it again completes it. Does nothing if checksums are on already.
     *
     * @return the number of entries checksummed, zero if checksums were on already
     * @throws IllegalArgumentException if the queue no longer exists
     * @throws IllegalStateException    if appender IDs are held, the queue's meta file cannot be locked in time, or an
     *                                  entry has an invalid length
     */
    long enableChecksums();

    /**
     * Switches checksums off, with exclusive access, setting the checksum mode of the layout to
     * {@link org.tools4j.mmap.queue.config.ChecksumMode#OFF OFF}; the checksums stored with existing entries are
     * ignored from then on. Does nothing if checksums are off already.
     *
     * @throws IllegalArgumentException if the queue no longer exists
     * @throws IllegalStateException    if appender IDs are held, or the queue's meta file cannot be locked in time
     */
    void disableChecksums();

    /**
     * Releases all appender IDs that are held, for appenders of processes that crashed without releasing them, see
     * <a href="#appender-ids">Appender IDs</a>. Only release the IDs if no appender of the queue is running, as two
     * appenders with the same ID corrupt the queue.
     *
     * @return the IDs released, in ascending order, empty if none were held
     * @throws IllegalArgumentException if the queue no longer exists
     */
    int[] releaseAllAppenderIds();

    /**
     * Releases those of the given appender IDs that are held, for appenders of processes that crashed without releasing
     * them. Only release the IDs of appenders that are no longer running, see {@link #releaseAllAppenderIds()}.
     *
     * @param ids the appender IDs, each in {@code [0, 255]}
     * @return the IDs released, in the given order, without those that were not held
     * @throws IllegalArgumentException if the queue no longer exists, or an ID is invalid, releasing none
     */
    int[] releaseAppenderIds(int... ids);

    /**
     * Returns the admin of the queue stored in the given directory.
     *
     * @param directory the queue directory
     * @return a queue admin
     * @throws IllegalArgumentException if the queue does not exist
     */
    static QueueAdmin of(final File directory) {
        return new QueueAdminImpl(directory);
    }
}
