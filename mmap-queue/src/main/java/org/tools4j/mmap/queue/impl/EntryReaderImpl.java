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
import org.tools4j.mmap.queue.api.EntryReader;
import org.tools4j.mmap.queue.api.Index;
import org.tools4j.mmap.queue.api.ReadingContext;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.queue.impl.Exceptions.invalidIndexException;
import static org.tools4j.mmap.queue.impl.Exceptions.payloadMoveException;
import static org.tools4j.mmap.queue.impl.Headers.NULL_HEADER;

final class EntryReaderImpl implements EntryReader, Describable {

    private final String queueName;
    private final ReaderMappings mappings;
    private final Runnable onClose;
    private final DurabilityStatus durability;
    private final LifecycleListener lifecycleListener;
    private final ReadingContextImpl context;

    EntryReaderImpl(final String queueName, final ReaderMappings mappings, final Runnable onClose,
                    final DurabilityStatus durability,
                    final LifecycleListener lifecycleListener) {
        try {
            this.queueName = requireNonNull(queueName);
            this.mappings = requireNonNull(mappings);
            this.onClose = requireNonNull(onClose);
            this.durability = requireNonNull(durability);
            this.lifecycleListener = requireNonNull(lifecycleListener);
            this.context = new ReadingContextImpl(this);
        } catch (final Throwable t) {
            Closeables.closeOnFailure(mappings, t);
            throw t;
        }
        lifecycleListener.onOpened(this);
    }

    @Override
    public long lastIndex() {
        checkNotClosed();
        final DynamicMapping header = mappings.header();
        return header != null ? Headers.binarySearchLastIndex(header, Index.FIRST) : Index.NULL;
    }

    @Override
    public boolean hasEntry(final long index) {
        checkNotClosed();
        final DynamicMapping header = mappings.header();
        return header != null && Headers.hasNonEmptyHeaderAt(header, index);
    }

    @Override
    public ReadingContext reading(final long index) {
        checkNotClosed();
        return context.init(index);
    }

    @Override
    public ReadingContext readingFirst() {
        return reading(Index.FIRST);
    }

    @Override
    public ReadingContext readingLast() {
        return reading(Index.LAST);
    }

    @Override
    public DurabilityStatus durability() {
        return durability;
    }

    @Override
    public boolean isClosed() {
        return mappings.isClosed();
    }

    private void checkNotClosed() {
        if (isClosed()) {
            throw new IllegalStateException("Entry reader is closed");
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

    private static final class ReadingContextImpl implements ReadingContext {
        final EntryReaderImpl reader;
        final ReaderMappings mappings;
        final EntryFlyweight entry = new EntryFlyweight();
        long maxIndex;
        boolean closed;

        ReadingContextImpl(final EntryReaderImpl reader) {
            this.reader = requireNonNull(reader);
            this.mappings = requireNonNull(reader.mappings);
            this.maxIndex = Index.NULL;
            this.closed = true;
        }

        ReadingContext init(final long index) {
            if (!isClosed()) {
                close();
                throw new IllegalStateException("Reading context has not been closed");
            }
            if (index >= Index.FIRST && index <= Index.LAST) {
                initEntry(index);
            } else {
                //Index.NULL and any other out-of-range value are rejected: NULL is an output-only sentinel
                //("no such entry"), never a valid lookup input, so callers must check before chaining it in
                throw invalidIndexException(reader.readerName(), index);
            }
            closed = false;
            maxIndex = Math.max(maxIndex, entry.index());
            return this;
        }

        private void initEntry(final long index) {
            final DynamicMapping header = mappings.header();
            if (header == null) {
                entry.unwrap();
                return;
            }
            final long hdr = index != Index.LAST ?
                    Headers.moveAndGetHeader(header, index):
                    Headers.binarySearchAndGetLastHeader(header, Math.max(maxIndex, Index.FIRST));
            if (hdr == NULL_HEADER) {
                entry.unwrap();
                return;
            }
            final int appenderId = Headers.appenderId(hdr);
            final long position = Headers.payloadPosition(hdr);
            final DynamicMapping payload = mappings.payload(appenderId);
            if (!payload.moveTo(position, DynamicMapping.STRETCH_LENGTH)) {
                throw payloadMoveException(reader, appenderId, position);
            }
            final long actualIndex = index != Index.LAST ? index : Headers.indexForHeaderPosition(header.position());
            entry.wrap(payload.buffer(), actualIndex, mappings.checksums());
        }

        @Override
        public MemoryBuffer buffer() {
            return entry.buffer();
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
        public boolean hasEntry() {
            return index() != Index.NULL;
        }

        @Override
        public boolean isClosed() {
            return closed;
        }

        @Override
        public void close() {
            if (!closed) {
                entry.unwrap();
                closed = true;
            }
        }

        @Override
        public String toString() {
            return "ReadingContextImpl" +
                    ":queue=" + reader.queueName +
                    "|" + entry.toString("") +
                    "|closed=" + closed;
        }
    }

    String readerName() {
        return queueName + ".entryReader-" + System.identityHashCode(this);
    }

    @Override
    public StringBuilder describeTo(final StringBuilder sb) {
        return sb.append("EntryReaderImpl")
                .append(":queue=").append(queueName)
                .append("|closed=").append(isClosed());
    }

    @Override
    public String toString() {
        return Describable.describe(this);
    }
}
