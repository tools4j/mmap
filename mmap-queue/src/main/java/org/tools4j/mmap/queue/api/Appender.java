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
import org.tools4j.mmap.core.buffer.MemoryBuffer;

import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;

/**
 * API to append entries at the end of a {@link Queue}. Existing data can be appended through
 * {@link #append(MemoryBuffer, int, int)}. Alternatively a new entry can be coded directly into the
 * {@link AppendingContext#buffer() queue buffer} provided through {@link #appending(int)}.
 * <p>
 * Not thread-safe: an appender is used and closed by one thread at a time, a thread taking it over only after a
 * happens-before edge with the previous one; see {@link Queue#close()} for closing it with its queue.
 */
public interface Appender extends DurabilityStatus, Closeable {
    /**
     * Appends an entry copying the data provided in the given array.
     *
     * @param bytes entry data
     * @return  queue index at which entry was appended
     * @throws IllegalArgumentException if array length exceeds the
     *                                  {@linkplain org.tools4j.mmap.queue.config.QueueLayoutConfig#maxEntryLength() max entry length}
     * @throws IllegalStateException if the appender or the underlying queue is closed
     */
    long append(byte[] bytes);

    /**
     * Appends an entry copying the data provided in the given array.
     *
     * @param bytes entry data
     * @param offset offset of the entry data in the array
     * @param length length of the entry data
     * @return  queue index at which entry was appended
     * @throws IllegalArgumentException if length exceeds the {@linkplain org.tools4j.mmap.queue.config.QueueLayoutConfig#maxEntryLength() max entry length}
     * @throws IllegalStateException if the appender or the underlying queue is closed
     */
    long append(byte[] bytes, int offset, int length);

    /**
     * Appends an entry copying the data provided in the given buffer. Bytes will be copied from current
     * {@link ByteBuffer#position()} reading all {@link ByteBuffer#remaining()} bytes.
     * <p>
     * The source buffer will have its {@link ByteBuffer#position()} advanced as a result.
     *
     * @param buffer buffer containing entry data
     * @return  queue index at which entry was appended
     * @throws IllegalArgumentException if the buffer's remaining bytes exceed the
     *                                  {@linkplain org.tools4j.mmap.queue.config.QueueLayoutConfig#maxEntryLength() max entry length}
     * @throws IllegalStateException if the appender or the underlying queue is closed
     */
    long append(ByteBuffer buffer);

    /**
     * Appends an entry copying the data provided in the given buffer. Bytes will be copied from current
     * {@link ByteBuffer#position()} for the given length.
     * <p>
     * The source buffer will have its {@link ByteBuffer#position()} advanced as a result.
     *
     * @param buffer buffer containing entry data
     * @param length length of the entry data
     * @return  queue index at which entry was appended
     * @throws IllegalArgumentException if length exceeds the {@linkplain org.tools4j.mmap.queue.config.QueueLayoutConfig#maxEntryLength() max entry length}
     * @throws IllegalStateException if the appender or the underlying queue is closed
     */
    long append(ByteBuffer buffer, int length);

    /**
     * Appends an entry copying the data provided in the given buffer. Bytes will be copied from the buffer index to
     * the buffer index + length.
     * <p>
     * The source buffer will not have its {@link ByteBuffer#position()} advanced as a result.
     *
     * @param buffer buffer containing entry data
     * @param offset offset of the entry data in the buffer
     * @param length length of the entry data
     * @return  queue index at which entry was appended
     * @throws IllegalArgumentException if length exceeds the {@linkplain org.tools4j.mmap.queue.config.QueueLayoutConfig#maxEntryLength() max entry length}
     * @throws IllegalStateException if the appender or the underlying queue is closed
     */
    long append(ByteBuffer buffer, int offset, int length);

    /**
     * Appends an entry copying the data provided in the given buffer. For zero-copy coding directly into the queue
     * buffer the {@link #appending()} method can be used instead.
     *
     * @param buffer buffer containing entry data, direct or heap memory
     * @param offset offset of the entry data in the buffer
     * @param length length of the entry data
     * @return  queue index at which entry was appended
     * @throws IllegalArgumentException if length exceeds the {@linkplain org.tools4j.mmap.queue.config.QueueLayoutConfig#maxEntryLength() max entry length}
     * @throws IllegalStateException if the appender or the underlying queue is closed
     */
    long append(MemoryBuffer buffer, int offset, int length);

    /**
     * Provides an appending context for zero-copy encoding of the new entry into the queue
     * {@link AppendingContext#buffer() buffer}, with a capacity of the
     * {@linkplain org.tools4j.mmap.queue.config.QueueLayoutConfig#safeEntryLength() safe entry length}, the payload
     * overlap size, 64 KB by default; see {@link Queue#layout()}. The entry is appended at
     * the next payload position, where an entry of up to the safe entry length always fits.
     * <p>
     * Coding of the entry has to be committed when completed (or it can be aborted). This is best performed by using a
     * try-resource block:
     * <pre>
     * try (AppendingContext context = appending()) {
     *     MutableMemoryBuffer buffer = context.buffer();
     *     //code entry data into buffer here
     *     int length = ...;//actual number of bytes encoded
     *     context.commit(length);
     * }
     * </pre>
     *
     * @return appending context for writing of entry data
     * @throws IllegalStateException if the appender or the underlying queue is closed
     */
    AppendingContext appending();

    /**
     * Provides an appending context for zero-copy encoding of the new entry into the queue
     * {@link AppendingContext#buffer() buffer}, with the given capacity, up to the
     * {@linkplain org.tools4j.mmap.queue.config.QueueLayoutConfig#maxEntryLength() max entry length}, the payload region size plus the payload overlap size minus 8 bytes; see
     * {@link Queue#layout()}. An entry with a capacity exceeding the
     * {@linkplain org.tools4j.mmap.queue.config.QueueLayoutConfig#safeEntryLength() safe entry length} that does not
     * fit at the next payload position starts at the next payload region instead, leaving the rest of the current
     * region unused. The entry is committed or aborted as with {@link #appending()}.
     *
     * @param capacity the maximum length of the entry data in bytes
     * @return appending context for writing of entry data
     * @throws IllegalArgumentException if capacity exceeds the max entry length
     * @throws IllegalStateException if the appender or the underlying queue is closed
     */
    AppendingContext appending(int capacity);

    /**
     * Returns the index of the last entry appended through this appender; entries appended earlier by other appenders,
     * also with the same appender ID, are not counted.
     *
     * @return the last appended index, {@link Index#NULL} if no entry was appended through this appender
     * @throws IllegalStateException if the appender is closed
     */
    long lastAppendedIndex();

    /**
     * Requests the entries up to the {@linkplain #lastAppendedIndex() last appended index} to be synced, and returns
     * right away; like {@link Durability#requestSync(long) requestSync(index)} of the queue with the last appended
     * index, or with the last entry this appender saw when it caught up with other appenders if later.
     *
     * @return the durable index, which may be lower than the last appended index
     * @throws IllegalStateException if the appender or the queue is closed, the queue does not sync, or syncing was
     *                               {@linkplain SyncState#ABORTED aborted}
     * @throws UncheckedIOException  if a sync of the queue failed
     * @see #durability()
     */
    long requestSync();

    /**
     * Requests the entries up to the {@linkplain #lastAppendedIndex() last appended index} to be synced, and waits
     * until they are, or until the given time elapsed; like {@link Durability#sync(long, long, TimeUnit) sync(index, maxWait, unit)} of the
     * queue with the index of {@link #requestSync()}.
     *
     * @param maxWait the maximum time to wait
     * @param unit    the unit of the maximum time
     * @return the durable index, lower than the last appended index if the time elapsed first
     * @throws IllegalStateException if the appender or the queue is closed, the queue does not sync, or syncing was
     *                               {@linkplain SyncState#ABORTED aborted}, also while waiting
     * @throws UncheckedIOException  if a sync of the queue failed, also while waiting
     */
    long sync(long maxWait, TimeUnit unit);

    /**
     * Returns true if all entries appended through this appender are synced, that is, the
     * {@linkplain DurabilityStatus#durableIndex() durable index} is at or after the
     * {@linkplain #lastAppendedIndex() last appended index}; also if none was appended. Allocation-free, for instance to busy spin until the entries are durable after {@link #requestSync()}:
     * <pre>
     * appender.requestSync();
     * while (!appender.isSynced()) {
     *     Thread.onSpinWait();
     * }
     * </pre>
     *
     * @return true if all entries appended through this appender are synced
     * @throws IllegalStateException if the appender or the queue is closed
     */
    boolean isSynced();

    /**
     * Returns the durability status of the queue: its durable index and sync state, for instance to busy spin until
     * an entry is durable after {@link #requestSync()}. Allocation-free; the status is thread-safe, unlike this appender,
     * and usable as long as the queue is open, also after this appender is closed.
     *
     * @return the durability status of the queue
     */
    DurabilityStatus durability();
}
