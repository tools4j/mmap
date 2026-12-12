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
import org.tools4j.mmap.core.base.ErrorListener;
import org.tools4j.mmap.core.base.LifecycleListener;
import org.tools4j.mmap.core.buffer.MemoryBuffer;
import org.tools4j.mmap.core.internal.Closeables;
import org.tools4j.mmap.mapping.api.DynamicMapping;
import org.tools4j.mmap.queue.api.DurabilityStatus;
import org.tools4j.mmap.queue.api.EntryHandler;
import org.tools4j.mmap.queue.api.Index;
import org.tools4j.mmap.queue.api.Poller;
import org.tools4j.mmap.queue.api.SyncState;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.queue.impl.Exceptions.invalidIndexException;
import static org.tools4j.mmap.queue.impl.Exceptions.payloadMoveException;
import static org.tools4j.mmap.queue.impl.Headers.NULL_HEADER;

final class PollerImpl implements Poller, Describable {

    private final String queueName;
    private final ReaderMappings mappings;
    private final Runnable onClose;
    private final DurableLimit durableLimit;
    private final LifecycleListener lifecycleListener;
    private final ErrorListener errorListener;
    private long nextIndex;
    private long currentIndex;
    private long currentHeader;
    /** True once the header has been mapped, distinguishing PENDING_NEXT from PENDING_OPEN */
    private boolean opened;
    /** Written by close() only, so that a poll racing a close from another thread cannot reopen the poller */
    private boolean closed;
    private final EntryHeaderFlyweight entryHeader = new EntryHeaderFlyweight();

    PollerImpl(final String queueName, final ReaderMappings mappings, final Runnable onClose,
               final DurableLimit durableLimit,
               final LifecycleListener lifecycleListener,
               final ErrorListener errorListener) {
        try {
            this.queueName = requireNonNull(queueName);
            this.mappings = requireNonNull(mappings);
            this.onClose = requireNonNull(onClose);
            this.durableLimit = requireNonNull(durableLimit);
            this.lifecycleListener = requireNonNull(lifecycleListener);
            this.errorListener = requireNonNull(errorListener);
            this.nextIndex = Index.FIRST;
            this.currentIndex = Index.NULL;
            this.currentHeader = NULL_HEADER;
        } catch (final Throwable t) {
            Closeables.closeOnFailure(mappings, t);
            throw t;
        }
        lifecycleListener.onOpened(this);
    }

    @Override
    public long currentIndex() {
        return currentIndex;
    }

    @Override
    public long nextIndex() {
        return nextIndex;
    }

    @Override
    public void seekFirst() {
        checkNotClosed();
        nextIndex = Index.FIRST;
    }

    @Override
    public void seekLast() {
        checkNotClosed();
        nextIndex = Index.LAST;
    }

    @Override
    public void seekEnd() {
        checkNotClosed();
        nextIndex = Index.END;
    }

    @Override
    public void seek(final long index) {
        checkNotClosed();
        if (index < 0) {
            throw invalidIndexException(pollerName(), index);
        }
        nextIndex = index;
    }

    @Override
    public int poll(final EntryHandler entryHandler) {
        requireNonNull(entryHandler);
        int result = UNKNOWN_ERROR;
        final EntryHeaderFlyweight header;
        final long moveNext;
        try {
            result = moveHeaderToNext();
            if (result != ENTRY_POLLED) {
                return result;
            }
            header = entryHeader;
            header.wrap(payloadBuffer(), currentIndex, mappings.checksums());
            final int length = header.length();
            result = HANDLER_ERROR;
            moveNext = entryHandler.onEntry(header, header.buffer(), EntryHeaderFlyweight.OFFSET_PAYLOAD, length);
        } catch (final Exception e) {
            if (result == HANDLER_ERROR) {
                errorListener.onError(this, "Unexpected exception thrown by entry handler", e);
                return HANDLER_ERROR;
            } else {
                errorListener.onError(this, "Unexpected exception when polling", e);
                return UNKNOWN_ERROR;
            }
        }
        nextIndex = nextIndex(header.index(), moveNext);
        return ENTRY_POLLED;
    }

    private MemoryBuffer payloadBuffer() {
        final long header = currentHeader;
        final int appenderId = Headers.appenderId(header);
        final long payloadPosition = Headers.payloadPosition(header);
        final DynamicMapping mapping = mappings.payload(appenderId);
        if (mapping.moveTo(payloadPosition, DynamicMapping.STRETCH_LENGTH)) {
            return mapping.buffer();
        }
        throw payloadMoveException(this, appenderId, payloadPosition);
    }

    private int moveHeaderToNext() {
        final long nex = nextIndex;
        final long cur = currentIndex;
        if (cur == nex) {
            return cur >= 0 ? ENTRY_POLLED : BEFORE_FIRST;
        }
        final int upd;
        if (cur < nex) {
            upd = cur < Index.MAX ? moveTo(cur, 1) : AFTER_MAX;
        } else {
            upd = cur > Index.FIRST ? moveTo(cur, -1) : BEFORE_FIRST;
        }
        return (upd == CURSOR_MOVED && currentIndex == nex) ? ENTRY_POLLED : upd;
    }

    private int moveTo(final long curIndex, final int inc) {
        if (closed) {
            return CLOSED;
        }
        final long index = curIndex + inc;
        final long position = Headers.headerPositionForIndex(index);
        final DynamicMapping headerMapping = mappings.header();
        if (headerMapping == null || !headerMapping.moveTo(position, Headers.HEADER_LENGTH)) {
            return opened ? PENDING_NEXT : PENDING_OPEN;
        }
        opened = true;
        final long header = durableLimit.covers(index) ? headerMapping.buffer().getLongAcquire(0) : NULL_HEADER;
        if (header == NULL_HEADER) {
            final long next = nextIndex;
            if (next > Index.MAX && inc > 0) {
                //noinspection ConstantValue
                assert next == Index.LAST || next == Index.END : "invalid special index";
                if (index > 0 && next == Index.LAST) {
                    nextIndex = index - 1;
                    return CURSOR_MOVED;
                }
                nextIndex = index;
            }
            return PENDING_NEXT;
        }
        currentIndex = index;
        currentHeader = header;
        return CURSOR_MOVED;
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
        return closed;
    }

    private void checkNotClosed() {
        if (isClosed()) {
            throw new IllegalStateException("Poller " + pollerName() + " is closed");
        }
    }

    @Override
    public void close() {
        if (!isClosed()) {
            closed = true;
            nextIndex = Index.FIRST;
            currentIndex = Index.NULL;
            currentHeader = NULL_HEADER;
            mappings.close();
            onClose.run();
            lifecycleListener.onClosed(this);
        }
    }

    private static long nextIndex(final long currentIndex, final long move) {
        if (move > Index.MAX) {
            //move is the Move.LAST/Move.END sentinel, which equals Index.LAST/Index.END exactly (not a delta) - pass through
            return move;
        }
        if (move < -Index.MAX) {
            //move is the Move.FIRST sentinel; unlike LAST/END it doesn't numerically equal Index.FIRST, so translate explicitly
            return Index.FIRST;
        }
        final long nextIndex = currentIndex + move;
        return nextIndex >= 0 ? nextIndex : (move > 0 ? Index.END : Index.NULL);
    }

    String pollerName() {
        return queueName + ".poller-" + System.identityHashCode(this);
    }

    @Override
    public StringBuilder describeTo(final StringBuilder sb) {
        return sb.append("PollerImpl")
                .append(":queue=").append(queueName)
                .append("|currentIndex=").append(currentIndex)
                .append("|nextIndex=").append(nextIndex)
                .append("|closed=").append(isClosed());
    }

    @Override
    public String toString() {
        return Describable.describe(this);
    }
}
