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

import org.tools4j.mmap.core.base.Describable;
import org.tools4j.mmap.core.base.LifecycleListener;
import org.tools4j.mmap.core.buffer.MemoryBuffer;
import org.tools4j.mmap.core.internal.Closeables;
import org.tools4j.mmap.mapping.api.DynamicMapping;
import org.tools4j.mmap.queue.api.DurabilityStatus;
import org.tools4j.mmap.queue.api.Entry;
import org.tools4j.mmap.queue.api.EntryIterator;
import org.tools4j.mmap.queue.api.Index;
import org.tools4j.mmap.queue.api.IterableContext;
import org.tools4j.mmap.queue.api.IterationMode;
import org.tools4j.mmap.queue.api.SyncState;

import java.util.Iterator;
import java.util.NoSuchElementException;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.queue.impl.Exceptions.invalidIndexException;
import static org.tools4j.mmap.queue.impl.Exceptions.payloadMoveException;
import static org.tools4j.mmap.queue.impl.Headers.NULL_HEADER;

final class EntryIteratorImpl implements EntryIterator, Describable {

    private final String queueName;
    private final ReaderMappings mappings;
    private final Runnable onClose;
    private final DurableLimit durableLimit;
    private final LifecycleListener lifecycleListener;
    private final IterableContextImpl context;

    EntryIteratorImpl(final String queueName, final ReaderMappings mappings, final Runnable onClose,
                      final DurableLimit durableLimit,
                      final LifecycleListener lifecycleListener) {
        try {
            this.queueName = requireNonNull(queueName);
            this.mappings = requireNonNull(mappings);
            this.onClose = requireNonNull(onClose);
            this.durableLimit = requireNonNull(durableLimit);
            this.lifecycleListener = requireNonNull(lifecycleListener);
            this.context = new IterableContextImpl(this);
        } catch (final Throwable t) {
            Closeables.closeOnFailure(mappings, t);
            throw t;
        }
        lifecycleListener.onOpened(this);
    }

    @Override
    public IterableContext readingFrom(final long index) {
        checkNotClosed();
        return context.init(index);
    }

    @Override
    public IterableContext readingFromFirst() {
        return readingFrom(Index.FIRST);
    }

    @Override
    public IterableContext readingFromLast() {
        return readingFrom(Index.LAST);
    }

    @Override
    public IterableContext readingFromEnd() {
        return readingFrom(Index.END);
    }

    @Override
    public boolean durableOnly() {
        return durableLimit.durableOnly();
    }

    @Override
    public long durableIndex() {
        checkNotClosed();
        return durableLimit.durability().durableIndex();
    }

    @Override
    public SyncState syncState() {
        checkNotClosed();
        return durableLimit.durability().syncState();
    }

    @Override
    public DurabilityStatus durability() {
        return durableLimit.durability();
    }

    @Override
    public boolean isClosed() {
        return mappings.isClosed();
    }

    private void checkNotClosed() {
        if (isClosed()) {
            throw new IllegalStateException("Entry iterator is closed");
        }
    }

    @Override
    public void close() {
        if (!isClosed()) {
            mappings.close();
            onClose.run();
            lifecycleListener.onClosed(this);
        }
    }

    private static final class IterableContextImpl implements IterableContext, Iterator<Entry>, Entry {
        static final int FORWARD = 1;
        static final int BACKWARD = -1;
        static final int CLOSED = 0;
        final EntryIteratorImpl iterator;
        final ReaderMappings mappings;
        final EntryFlyweight entry = new EntryFlyweight();
        long startIndex;
        int increment;
        boolean continuous;
        long nextIndex;
        long nextHeader;
        long maxIndex;

        IterableContextImpl(final EntryIteratorImpl iterator) {
            this.iterator = requireNonNull(iterator);
            this.mappings = requireNonNull(iterator.mappings);
            this.startIndex = Index.NULL;
            this.increment = CLOSED;
            this.nextIndex = Index.NULL;
            this.nextHeader = NULL_HEADER;
            this.maxIndex = Index.NULL;
        }

        IterableContext init(final long index) {
            if (!isClosed()) {
                close();
                throw new IllegalStateException("Iterable context has not been closed");
            }
            this.startIndex = actualStartIndex(index);
            this.increment = FORWARD;
            this.continuous = false;
            this.nextIndex = Index.NULL;
            this.nextHeader = NULL_HEADER;
            this.entry.unwrap();
            return this;
        }

        private long actualStartIndex(final long index) {
            if (index >= 0 && index <= Index.MAX) {
                return index;
            }
            if (index < Index.LAST) {
                throw invalidIndexException(iterator.iteratorName(), index);
            }
            final DynamicMapping header = mappings.header();
            final long lastIndex;
            if (header == null) {
                lastIndex = Index.NULL;
            } else if (iterator.durableLimit.durableOnly()) {
                lastIndex = iterator.durableLimit.durableIndex();
            } else {
                lastIndex = Headers.binarySearchLastIndex(header, Math.max(maxIndex, Index.FIRST));
            }
            return lastIndex != Index.NULL ? (index == Index.LAST ? lastIndex : lastIndex + 1) : Index.FIRST;
        }

        @Override
        public Iterator<Entry> iterator() {
            if (isClosed()) {
                throw new IllegalStateException("Iterable context is closed");
            }
            nextIndex = startIndex;
            nextHeader = NULL_HEADER;
            entry.unwrap();
            return this;
        }

        private void updateMaxIndex(final long index) {
            if (index > maxIndex) {
                maxIndex = index;
            }
        }

        @Override
        public IterableContext forward() {
            return mode(FORWARD, false);
        }

        @Override
        public IterableContext backward() {
            return mode(BACKWARD, false);
        }

        @Override
        public IterableContext continuous() {
            return mode(FORWARD, true);
        }

        private IterableContext mode(final int increment, final boolean continuous) {
            if (isClosed()) {
                throw new IllegalStateException("Iterable context is closed");
            }
            this.increment = increment;
            this.continuous = continuous;
            return this;
        }

        @Override
        public IterationMode mode() {
            return continuous ? IterationMode.CONTINUOUS : increment < 0 ? IterationMode.BACKWARD :
                    IterationMode.FORWARD;
        }

        @Override
        public boolean hasNext() {
            final long next = nextIndex;
            if (next == Index.NULL) {
                return false;
            }
            long hdr = nextHeader;
            if (hdr != NULL_HEADER) {
                return true;
            }
            final DynamicMapping header = mappings.header();
            hdr = header != null && iterator.durableLimit.covers(next) ? Headers.moveAndGetHeader(header, next) :
                    NULL_HEADER;
            if (hdr != NULL_HEADER) {
                updateMaxIndex(next);
                nextHeader = hdr;
                return true;
            }
            if (!continuous) {
                //like Java collection iterators: once hasNext() returned false, it keeps returning false
                nextIndex = Index.NULL;
            }
            return false;
        }

        @Override
        public Entry next() {
            if (hasNext()) {
                final long cur = nextIndex;
                initEntry(nextHeader, cur);
                final long next = cur + increment;
                nextIndex = next >= Index.FIRST && next <= Index.MAX ? next : Index.NULL;
                nextHeader = NULL_HEADER;
                return this;
            }
            throw new NoSuchElementException();
        }

        private void initEntry(final long header, final long index) {
            assert header != NULL_HEADER : "header must not be null";
            final int appenderId = Headers.appenderId(header);
            final long position = Headers.payloadPosition(header);
            final DynamicMapping payload = mappings.payload(appenderId);
            if (!payload.moveTo(position, DynamicMapping.STRETCH_LENGTH)) {
                throw payloadMoveException(iterator, appenderId, position);
            }
            entry.wrap(payload.buffer(), index, mappings.checksums());
        }

        @Override
        public MemoryBuffer buffer() {
            return entry.buffer();
        }

        @Override
        public long startIndex() {
            return startIndex;
        }

        @Override
        public long index() {
            return entry.index();
        }

        @Override
        public int storedChecksum() {
            return entry.storedChecksum();
        }

        @Override
        public int computeChecksum() {
            return entry.computeChecksum();
        }

        @Override
        public boolean isClosed() {
            return increment == CLOSED;
        }

        @Override
        public void close() {
            if (!isClosed()) {
                entry.unwrap();
                startIndex = Index.NULL;
                nextIndex = Index.NULL;
                increment = CLOSED;
                continuous = false;
            }
        }

        @Override
        public String toString() {
            return "IterableContextImpl" +
                    ":queue=" + iterator.queueName +
                    "|mode=" + mode() +
                    "|startIndex=" + startIndex +
                    "|" + entry.toString("") +
                    "|closed=" + isClosed();
        }
    }

    String iteratorName() {
        return queueName + ".entryIterator-" + System.identityHashCode(this);
    }

    @Override
    public StringBuilder describeTo(final StringBuilder sb) {
        return sb.append("EntryIteratorImpl")
                .append(":queue=").append(queueName)
                .append("|closed=").append(isClosed());
    }

    @Override
    public String toString() {
        return Describable.describe(this);
    }

}
