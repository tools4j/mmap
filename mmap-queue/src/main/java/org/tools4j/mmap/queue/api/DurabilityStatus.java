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

/**
 * The durability status of the entries of a queue: how far they are synced to disk, and whether syncing works. The
 * read-only part of {@link Durability}, also implemented by the queue elements {@link Appender}, {@link Poller},
 * {@link EntryIterator}, {@link IndexReader} and {@link EntryReader}, so that parts of a program given only those can
 * read it.
 * <p>
 * Allocation-free, also for busy spinning on the {@linkplain #durableIndex() durable index}. The status returned by
 * {@code durability()} of the queue or of a queue element is thread-safe and usable as long as the queue is open, also
 * after the queue element it was obtained from is closed. A queue element itself follows its own contract: used by one
 * thread at a time, and throwing once it is closed.
 */
public interface DurabilityStatus {
    /**
     * Returns the durable index: the entries up to it are synced to disk.
     *
     * @return the durable index, {@link Index#NULL} if no entry is durable or the queue does not sync
     * @throws IllegalStateException if the queue is closed, or the queue element called is closed
     */
    long durableIndex();

    /**
     * Returns the sync state of the queue.
     *
     * @return {@link SyncState#OFF OFF} if the queue does not sync, {@link SyncState#FAILED FAILED} if a sync failed,
     *         {@link SyncState#ABORTED ABORTED} if syncing of this queue instance was aborted after another error, and
     *         {@link SyncState#OK OK} otherwise
     * @throws IllegalStateException if the queue is closed, or the queue element called is closed
     */
    SyncState syncState();
}
