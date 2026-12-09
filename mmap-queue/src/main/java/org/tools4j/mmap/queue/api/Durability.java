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

import java.io.UncheckedIOException;
import java.util.concurrent.TimeUnit;

/**
 * Durability of the entries of a queue: entries up to the {@linkplain #durableIndex() durable index} are synced to
 * disk, so that they survive a crash of the machine, not only of the process. Entries are synced in the background,
 * at the {@linkplain org.tools4j.mmap.queue.config.DurabilityConfig#syncIntervalNanos() sync interval} of the queue
 * instance and on request, in rounds covering all entries appended so far, by all appenders of all processes.
 * <p>
 * The durable index is shared by all instances of the queue, also in other processes, and only ever raised. An index
 * not appended yet can be requested too: it is synced once it is appended.
 * <p>
 * Obtained through {@link Queue#durability()}; thread-safe, but like the queue elements not to be used concurrently
 * with or after {@link Queue#close()}.
 */
public interface Durability {
    /**
     * Returns the durable index: the entries up to it are synced to disk.
     *
     * @return the durable index, {@link Index#NULL} if no entry is durable or the queue does not sync
     * @throws IllegalStateException if the queue is closed
     */
    long durableIndex();

    /**
     * Returns the sync state of the queue.
     *
     * @return {@link SyncState#OFF OFF} if the queue does not sync, {@link SyncState#FAILED FAILED} if a sync failed,
     *         and {@link SyncState#OK OK} otherwise
     * @throws IllegalStateException if the queue is closed
     */
    SyncState syncState();

    /**
     * Returns the interval at which this queue instance syncs the entries appended so far in the background.
     *
     * @return the sync interval in nanoseconds, zero if it syncs only on request
     */
    long syncIntervalNanos();

    /**
     * Requests the entries up to the given index to be synced, and returns right away. Requests of several threads
     * are served together by the next sync round.
     *
     * @param index the index up to which the entries are to be synced
     * @return the durable index, which may be lower than the given index
     * @throws IllegalStateException if the queue is closed, read-only or does not sync
     * @throws UncheckedIOException  if a sync of the queue failed
     */
    long requestSync(long index);

    /**
     * Requests the entries up to the given index to be synced, and waits until they are, or until the given time
     * elapsed. The calling thread waits with a back-off of spinning, yielding and parking, unlike the spinning waits
     * elsewhere in the library, since syncing takes milliseconds; callers spinning themselves use
     * {@link #requestSync(long)} and {@link #durableIndex()}.
     *
     * @param index   the index up to which the entries are to be synced
     * @param maxWait the maximum time to wait
     * @param unit    the unit of the maximum time
     * @return the durable index, lower than the given index if the time elapsed first
     * @throws IllegalStateException if the queue is closed, read-only or does not sync
     * @throws UncheckedIOException  if a sync of the queue failed, also while waiting
     */
    long sync(long index, long maxWait, TimeUnit unit);
}
