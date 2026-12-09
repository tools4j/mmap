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

import org.tools4j.mmap.core.base.Closeable;
import org.tools4j.mmap.core.base.ErrorListener;
import org.tools4j.mmap.core.base.LifecycleListener;
import org.tools4j.mmap.core.buffer.MemoryBuffer;
import org.tools4j.mmap.core.idle.Idler;
import org.tools4j.mmap.mapping.api.FixedMapping;
import org.tools4j.mmap.mapping.api.Mappings;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.queue.api.Durability;
import org.tools4j.mmap.queue.api.Index;
import org.tools4j.mmap.queue.api.SyncState;
import org.tools4j.mmap.queue.config.QueueLayoutConfig;
import org.tools4j.mmap.queue.config.SyncMode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.core.internal.CacheLines.CACHE_LINE_LENGTH;

/**
 * Implementation of {@link Durability}, one per queue instance. The state is read through one read-only fixed mapping
 * of the sync file, created when first needed and shared by all threads: its address is fixed, and reading it changes
 * no state of the mapping.
 */
final class DurabilityImpl implements Durability, Closeable {
    private static final int PADDING = CACHE_LINE_LENGTH / Long.BYTES;
    private static final int REQUESTED_INDEX = PADDING;

    private final QueueFiles files;
    private final boolean writable;
    private final long syncIntervalNanos;
    private final Supplier<? extends QueueLayoutConfig> layout;
    private final LifecycleListener lifecycleListener;
    private final ErrorListener errorListener;
    private final AtomicReference<FixedMapping> syncFile = new AtomicReference<>();
    /** The requested index alone on its cache line, as appending threads raise it while the syncer reads it */
    private final AtomicLongArray requested = new AtomicLongArray(REQUESTED_INDEX + 1 + PADDING);
    private volatile boolean closed;

    DurabilityImpl(final QueueFiles files,
                   final boolean writable,
                   final long syncIntervalNanos,
                   final Supplier<? extends QueueLayoutConfig> layout,
                   final LifecycleListener lifecycleListener,
                   final ErrorListener errorListener) {
        this.files = requireNonNull(files);
        this.writable = writable;
        this.syncIntervalNanos = syncIntervalNanos;
        this.layout = requireNonNull(layout);
        this.lifecycleListener = requireNonNull(lifecycleListener);
        this.errorListener = requireNonNull(errorListener);
        this.requested.set(REQUESTED_INDEX, Index.NULL);
    }

    @Override
    public long durableIndex() {
        final MemoryBuffer state = syncFileState();
        return state == null ? Index.NULL : QueueSyncFile.visibleIndex(state);
    }

    @Override
    public SyncState syncState() {
        final MemoryBuffer state = syncFileState();
        if (state == null) {
            return SyncState.OFF;
        }
        return QueueSyncFile.failed(state) ? SyncState.FAILED : SyncState.OK;
    }

    @Override
    public long syncIntervalNanos() {
        return syncIntervalNanos;
    }

    @Override
    public long requestSync(final long index) {
        final MemoryBuffer state = requestableSyncFileState();
        raiseRequestedIndex(index);
        return QueueSyncFile.visibleIndex(state);
    }

    @Override
    public long sync(final long index, final long maxWait, final TimeUnit unit) {
        final MemoryBuffer state = requestableSyncFileState();
        raiseRequestedIndex(index);
        final long start = System.nanoTime();
        final long maxWaitNanos = unit.toNanos(maxWait);
        final Idler idler = Idler.backoff();
        int idleCount = 0;
        long durable;
        while ((durable = QueueSyncFile.visibleIndex(state)) < index && System.nanoTime() - start < maxWaitNanos) {
            idleCount = idler.idle(idleCount);
            validateNotClosed();
            validateNotFailed(state);
        }
        return durable;
    }

    /** Returns the requested index, the highest index requested so far, {@link Index#NULL} if none */
    long requestedIndex() {
        //NOTE: acquire pairs with the raising CAS, so that the syncer sees the entries appended before the request
        return requested.getAcquire(REQUESTED_INDEX);
    }

    private void raiseRequestedIndex(final long index) {
        //NOTE: opaque suffices, the CAS checks the value read
        long current = requested.getOpaque(REQUESTED_INDEX);
        while (current < index) {
            final long witness = requested.compareAndExchange(REQUESTED_INDEX, current, index);
            if (witness == current) {
                return;
            }
            current = witness;
        }
    }

    /** Returns the state of a queue whose entries can be requested to be synced, throwing otherwise */
    private MemoryBuffer requestableSyncFileState() {
        if (!writable) {
            throw new IllegalStateException("Queue " + files.queueName() + " is read-only, syncing its entries is " +
                    "requested by queue instances that can append");
        }
        //NOTE: a writable queue exists, so null means that it does not sync
        final MemoryBuffer state = syncFileState();
        if (state == null) {
            throw new IllegalStateException("Queue " + files.queueName() + " does not sync its entries, " +
                    "its sync mode is " + SyncMode.OFF);
        }
        validateNotFailed(state);
        return state;
    }

    private void validateNotFailed(final MemoryBuffer state) {
        if (QueueSyncFile.failed(state)) {
            throw new UncheckedIOException(new IOException("A sync of queue " + files.queueName() + " failed: " +
                    "its entries are synced no more until it is repaired"));
        }
    }

    private void validateNotClosed() {
        if (closed) {
            throw new IllegalStateException("Queue is closed: " + files.queueName());
        }
    }

    /** Returns the state in the sync file, or null if the queue does not sync, or does not exist yet */
    private MemoryBuffer syncFileState() {
        validateNotClosed();
        final FixedMapping existing = syncFile.get();
        if (existing != null) {
            return existing.buffer();
        }
        final QueueLayoutConfig current = layout.get();
        if (current == null || current.syncMode() != SyncMode.ON) {
            return null;
        }
        final FixedMapping created = Mappings.fixedMapping(files.syncFile(), OpenMode.READ_ONLY, 0,
                QueueSyncFile.LENGTH, lifecycleListener, errorListener);
        final FixedMapping winner = syncFile.compareAndExchange(null, created);
        if (winner != null) {
            created.close();
            return winner.buffer();
        }
        //NOTE: close() may have missed the mapping if it ran concurrently, so we close it ourselves unless it did
        if (closed) {
            if (syncFile.compareAndSet(created, null)) {
                created.close();
            }
            validateNotClosed();
        }
        return created.buffer();
    }

    @Override
    public boolean isClosed() {
        return closed;
    }

    @Override
    public void close() {
        closed = true;
        final FixedMapping mapping = syncFile.getAndSet(null);
        if (mapping != null) {
            mapping.close();
        }
    }

    @Override
    public String toString() {
        return "DurabilityImpl:queue=" + files.queueName() + "|closed=" + closed;
    }
}
