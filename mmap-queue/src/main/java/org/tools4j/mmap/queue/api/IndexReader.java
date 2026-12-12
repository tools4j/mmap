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

/**
 * API for reading and checking entry indices of a {@link Queue}, the entries a reader can read: all committed entries,
 * or the durable entries only if the reader is {@linkplain #durableOnly() durable only}. Also the
 * {@linkplain DurabilityStatus durability status} of the queue, and its {@linkplain #lastCommittedIndex() last
 * committed index}, for instance to compare it with the {@linkplain #durableIndex() durable index}.
 * <p>
 * Not thread-safe: an index reader is used and closed by one thread at a time, a thread taking it over only after a
 * happens-before edge with the previous one; see {@link Queue#close()} for closing it with its queue.
 */
public interface IndexReader extends DurabilityStatus, Closeable {

    /**
     * Returns true if this reader reads durable entries only, those up to the {@linkplain #durableIndex() durable
     * index}, as configured for {@linkplain org.tools4j.mmap.queue.config.ReaderConfig#durableOnly() entry readers};
     * then the index methods of this reader see the durable entries only. Always false for an index reader
     * {@linkplain Queue#createIndexReader() created} as such.
     *
     * @return true if this reader reads durable entries only
     */
    boolean durableOnly();

    /**
     * Returns the index of the first entry, or {@link Index#NULL} if there is none; of the first durable entry if
     * {@linkplain #durableOnly() durable only}.  Note that if there is an entry, the returned value will always be
     * zero.
     *
     * @return zero if there is an entry, and {@link Index#NULL} otherwise
     * @throws IllegalStateException if queue or this index reader is closed, or if durable only and the queue does
     *                               not sync
     */
    default long firstIndex() {
        return hasEntry(Index.FIRST) ? Index.FIRST : Index.NULL;
    }

    /**
     * Returns the index of the last entry this reader can read: the {@linkplain #durableIndex() durable index} if
     * {@linkplain #durableOnly() durable only}, else the {@linkplain #lastCommittedIndex() last committed index}.
     * <p>
     * Note that consecutive calls may return different results if entries are appended or synced in the background.
     * Note also that unless durable only, this is not an instant operation and the method should not be called from a
     * latency sensitive context.
     *
     * @return a non-negative entry index of the last entry this reader can read, or {@link Index#NULL} if there is
     *         none
     * @throws IllegalStateException if queue or this index reader is closed, or if durable only and the queue does
     *                               not sync
     */
    long lastIndex();

    /**
     * Returns the index of the last entry committed to the queue, durable or not; the same as {@link #lastIndex()}
     * unless {@linkplain #durableOnly() durable only}.
     * <p>
     * Note that consecutive calls may return different results if entries are appended in the background.  Note also
     * that this is not an instant operation and the method should not be called from a latency sensitive context.
     *
     * @return a non-negative entry index of the last entry in the queue, or {@link Index#NULL} if the queue is empty
     * @throws IllegalStateException if queue or this index reader is closed
     */
    long lastCommittedIndex();

    /**
     * Returns true if an entry this reader can read exists at the specified index, and false otherwise; only a
     * durable entry if {@linkplain #durableOnly() durable only}.
     *
     * @param index zero-based entry index
     * @return true if an entry is available at the given index, and false otherwise
     * @throws IllegalStateException if queue or this index reader is closed, or if durable only and the queue does
     *                               not sync
     */
    boolean hasEntry(long index);

    /**
     * Returns the number of entries this reader can read, or zero if there are none; the durable entries if
     * {@linkplain #durableOnly() durable only}.
     * <p>
     * Note that consecutive calls may return different results if entries are appended in the background.  Note also
     * that this is not an instant operation and the method should not be called from a latency sensitive context.
     *
     * @return the current number of entries this reader can read
     * @see #lastIndex()
     * @throws IllegalStateException if queue or this index reader is closed, or if durable only and the queue does
     *                               not sync
     */
    default long size() {
        return 1 + lastIndex();//works also with NULL
    }

    /**
     * Returns true if there is no entry this reader can read, and false otherwise; no durable entry if
     * {@linkplain #durableOnly() durable only}.
     *
     * @return true if there is no entry this reader can read, and false otherwise
     * @throws IllegalStateException if queue or this index reader is closed, or if durable only and the queue does
     *                               not sync
     */
    default boolean isEmpty() {
        return !hasEntry(Index.FIRST);
    }

    /**
     * Returns the durability status of the queue: its durable index and sync state. Allocation-free; the status is
     * thread-safe, unlike this reader, and usable as long as the queue is open, also after this reader is closed.
     *
     * @return the durability status of the queue
     */
    DurabilityStatus durability();
}
