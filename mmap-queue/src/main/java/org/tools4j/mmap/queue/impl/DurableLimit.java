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

import org.tools4j.mmap.queue.api.DurabilityStatus;
import org.tools4j.mmap.queue.api.Index;
import org.tools4j.mmap.queue.api.SyncState;

import static java.util.Objects.requireNonNull;

/**
 * The last index a reader may read: the durable index for a durable-only reader, else unlimited. The durable index
 * last read is kept, and read again from the sync file only for an index after it, so that reading below it costs one
 * compare, and an unlimited reader never reads it. Allocated once per reader, on creation; not thread-safe, like the
 * reader owning it.
 */
final class DurableLimit {
    private final DurabilityStatus durability;
    private final boolean durableOnly;
    private long limit;
    /** True once the queue was found to sync, which a durable-only reader checks when it first reads the limit */
    private boolean syncing;

    /**
     * Creates the limit of a reader.
     *
     * @param durability  the durability status of the queue
     * @param durableOnly true if the reader reads durable entries only
     */
    DurableLimit(final DurabilityStatus durability, final boolean durableOnly) {
        this.durability = requireNonNull(durability);
        this.durableOnly = durableOnly;
        this.limit = durableOnly ? Index.NULL : Long.MAX_VALUE;
    }

    DurabilityStatus durability() {
        return durability;
    }

    boolean durableOnly() {
        return durableOnly;
    }

    /**
     * Returns true if the entry at the given index may be read: always unless durable only, else if it is durable.
     * Only to be called once the queue exists, that is, its header file is mapped.
     *
     * @param index the index of the entry, zero or more
     * @return true if the entry may be read
     * @throws IllegalStateException if durable only and the queue does not sync
     */
    boolean covers(final long index) {
        return index <= limit || index <= durableIndex();
    }

    /**
     * Reads the durable index again and returns it, for durable-only readers; only to be called once the queue
     * exists, that is, its header file is mapped.
     *
     * @return the durable index, {@link Index#NULL} if no entry is durable yet
     * @throws IllegalStateException if the queue does not sync
     */
    long durableIndex() {
        assert durableOnly : "only durable-only readers read the durable index";
        final long durable = durability.durableIndex();
        if (!syncing) {
            if (durability.syncState() == SyncState.OFF) {
                throw new IllegalStateException("A durable-only reader needs a queue that syncs, but sync mode is " +
                        "off");
            }
            syncing = true;
        }
        limit = durable;
        return durable;
    }
}
