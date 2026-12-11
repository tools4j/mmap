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
 * not appended yet can be requested too: it is synced once it is appended. Closing an appender requests the entries
 * appended so far to be synced, and closing the queue syncs the requested entries before it returns, if syncing was
 * started, waiting up to the
 * {@linkplain org.tools4j.mmap.queue.config.DurabilityConfig#closeTimeoutNanos() close timeout}.
 * <p>
 * A queue instance that can append starts syncing when it is opened if it syncs at an interval, and otherwise with the
 * first request, unless {@link #startSyncing()} started it before. Starting allocates, once: the task, its registration
 * with the syncer runtime and, depending on the sharing policy, the runtime and its thread. Later requests allocate
 * nothing.
 * <p>
 * A sync that fails stops syncing of the queue, in all processes, until the queue is repaired: the state is then
 * {@link SyncState#FAILED FAILED}. Other errors abort syncing of this queue instance only, which reports them to the
 * error listener of the queue: the state is then {@link SyncState#ABORTED ABORTED} until syncing is
 * {@linkplain #startSyncing() started} again.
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
     *         {@link SyncState#ABORTED ABORTED} if syncing of this queue instance was aborted after another error, and
     *         {@link SyncState#OK OK} otherwise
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
     * are served together by the next sync round. The first request starts syncing unless it was started before,
     * which allocates, see {@link #startSyncing()}.
     *
     * @param index the index up to which the entries are to be synced
     * @return the durable index, which may be lower than the given index
     * @throws IllegalStateException if the queue is closed, read-only or does not sync, or if syncing was
     *                               {@linkplain SyncState#ABORTED aborted}
     * @throws UncheckedIOException  if a sync of the queue failed
     */
    long requestSync(long index);

    /**
     * Requests the entries up to the given index to be synced, and waits until they are, or until the given time
     * elapsed. The calling thread waits with a back-off of spinning, yielding and parking, unlike the spinning waits
     * elsewhere in the library, since syncing takes milliseconds; callers spinning themselves use
     * {@link #requestSync(long)} and {@link #durableIndex()}. Starts syncing like {@link #requestSync(long)}.
     *
     * @param index   the index up to which the entries are to be synced
     * @param maxWait the maximum time to wait
     * @param unit    the unit of the maximum time
     * @return the durable index, lower than the given index if the time elapsed first
     * @throws IllegalStateException if the queue is closed, read-only or does not sync, or if syncing was
     *                               {@linkplain SyncState#ABORTED aborted}, also while waiting
     * @throws UncheckedIOException  if a sync of the queue failed, also while waiting
     */
    long sync(long index, long maxWait, TimeUnit unit);

    /**
     * Starts syncing unless it is running. Calling this method is normally not required: a queue instance syncing at
     * an interval starts syncing when it is opened, and one syncing only on request starts with the first
     * {@linkplain #requestSync(long) request}, or when an appender closes. Calling it is useful
     * <ul>
     *   <li>to start syncing up front, so that the first request need not start it: starting gets the syncer runtime
     *       from the
     *       {@linkplain org.tools4j.mmap.queue.config.DurabilityConfig#syncerRuntimeSupplier() durability configuration}
     *       and allocates the sync task and its registration with the runtime, as well as the runtime itself depending
     *       on its sharing policy;</li>
     *   <li>to restart syncing after it was {@linkplain SyncState#ABORTED aborted}, with a runtime from the supplier
     *       again. Only this method restarts aborted syncing, not requests, so that a persistent error is not repeated
     *       and reported over and over.</li>
     * </ul>
     *
     * @throws IllegalStateException if the queue is closed, read-only or does not sync
     * @throws UncheckedIOException  if a sync of the queue failed, which only a repair of the queue recovers from
     * @throws RuntimeException      if getting the syncer runtime or registering with it fails, for instance as it
     *                               was stopped, leaving syncing aborted
     */
    void startSyncing();
}
