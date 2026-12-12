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
 * API for sequential read access of entries from a {@link Queue}.
 * <p>
 * The {@code reading..} methods return an {@link IterableContext} to iterate over entries from a start index. By
 * default it iterates {@linkplain IterableContext#forward() forward} and its iterators end once
 * {@link java.util.Iterator#hasNext() hasNext()} returns false. It can also iterate
 * {@linkplain IterableContext#backward() backward}, or {@linkplain IterableContext#continuous() continuously},
 * returning entries appended later like a continuous query; see {@link IterationMode}.
 * <p>
 * Not thread-safe: an entry iterator is used and closed by one thread at a time, a thread taking it over only after a
 * happens-before edge with the previous one; see {@link Queue#close()} for closing it with its queue.
 */
public interface EntryIterator extends DurabilityStatus, Closeable {
    /**
     * Returns the reading context to iterate over the entries of the queue starting from the specified entry index.
     * <p>
     * The returned iterable should be closed after using, and it is recommended to use a try-resource statement like
     * in the following example:
     * <pre>
     * long start = 123;
     * try (IterableContext iterable = entryIterator.readingFrom(start)) {
     *     for (Entry entry : iterable) {
     *         byte byte0 = entry.buffer().get(0);
     *         ...
     *     }
     * }
     * </pre>
     * Note that the returned iterable can still be used if the queue was empty when calling this method: entries
     * appended later are returned by iterators obtained after appending, or by a
     * {@linkplain IterableContext#continuous() continuous} iterator.
     *
     * @param index zero-based entry index from which to start, or {@link Index#LAST} or {@link Index#END} to start
     *              from the last entry or from the end of the queue, respectively
     * @return an entry iterable that can be used in a for-loop
     * @throws IllegalArgumentException if index is negative (including {@link Index#NULL})
     */
    IterableContext readingFrom(long index);

    /**
     * Returns the reading context to iterate over the entries of the queue starting from the first entry.
     * <p>
     * The returned iterable should be closed after using, and it is recommended to use a try-resource statement like
     * in the following example:
     * <pre>
     * try (IterableContext iterable = entryIterator.readingFromFirst()) {
     *     for (Entry entry : iterable) {
     *         byte byte0 = entry.buffer().get(0);
     *         ...
     *     }
     * }
     * </pre>
     * Note that the returned iterable can still be used if the queue was empty when calling this method: entries
     * appended later are returned by iterators obtained after appending, or by a
     * {@linkplain IterableContext#continuous() continuous} iterator.
     *
     * @return an entry iterable that can be used in a for-loop
     */
    IterableContext readingFromFirst();

    /**
     * Returns the reading context to iterate over the entries of the queue starting from the last entry.
     * <p>
     * The returned iterable should be closed after using, and it is recommended to use a try-resource statement like
     * in the following example:
     * <pre>
     * try (IterableContext iterable = entryIterator.readingFromLast().backward()) {
     *     for (Entry entry : iterable) {
     *         byte byte0 = entry.buffer().get(0);
     *         ...
     *     }
     * }
     * </pre>
     * Note that the returned iterable can still be used if the queue was empty when calling this method: entries
     * appended later are returned by iterators obtained after appending, or by a
     * {@linkplain IterableContext#continuous() continuous} iterator.
     * <p>
     * Note that this is not an instant operation and the method should not be called from a latency sensitive context.
     *
     * @return an entry iterable that can be used in a for-loop
     */
    IterableContext readingFromLast();

    /**
     * Returns the reading context to iterate over the entries of the queue starting from the end of the queue
     * <i>after</i> the last entry, that is, over entries appended later. This is typically used with a
     * {@linkplain IterableContext#continuous() continuous} iterator, as in the example below.
     * <p>
     * The returned iterable should be closed after using, and it is recommended to use a try-resource statement like
     * in the following example:
     * <pre>
     * try (IterableContext iterable = entryIterator.readingFromEnd().continuous()) {
     *     Iterator&lt;Entry&gt; entries = iterable.iterator();
     *     while (running) {
     *         while (entries.hasNext()) {
     *             byte byte0 = entries.next().buffer().get(0);
     *             ...
     *         }
     *         //no new entry yet, idle and try again
     *     }
     * }
     * </pre>
     * Note that the returned iterable can still be used if the queue was empty when calling this method: entries
     * appended later are returned by iterators obtained after appending, or by a
     * {@linkplain IterableContext#continuous() continuous} iterator.
     * <p>
     * Note that this is not an instant operation and the method should not be called from a latency sensitive context.
     *
     * @return an entry iterable that can be used in a for-loop
     */
    IterableContext readingFromEnd();

    /**
     * Returns true if this entry iterator reads durable entries only, those up to the {@linkplain #durableIndex() durable index},
     * as {@linkplain org.tools4j.mmap.queue.config.ReaderConfig#durableOnly() configured}.
     *
     * @return true if this entry iterator reads durable entries only
     */
    boolean durableOnly();

    /**
     * Returns the durability status of the queue: its durable index and sync state. Allocation-free; the status is
     * thread-safe, unlike this entry iterator, and usable as long as the queue is open, also after this entry iterator is closed.
     *
     * @return the durability status of the queue
     */
    DurabilityStatus durability();
}
