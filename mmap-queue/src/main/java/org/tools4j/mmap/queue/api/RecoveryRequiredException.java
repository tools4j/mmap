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

import org.tools4j.mmap.queue.admin.QueueAdmin;

import java.io.Serial;

/**
 * Thrown when a queue is opened for writing in {@link org.tools4j.mmap.queue.config.RecoveryMode#MANUAL MANUAL}
 * recovery mode and recovering it would remove entries: the queue is left unchanged, to be inspected and repaired
 * through {@link QueueAdmin}.
 */
public final class RecoveryRequiredException extends IllegalStateException {
    @Serial
    private static final long serialVersionUID = 1L;

    /** The durable index, {@link Index#NULL} if no entry is durable */
    private final long durableIndex;
    /** The index after the last entry with a header */
    private final long endIndex;
    /** The number of invalid entries */
    private final long invalidEntries;
    /** The index of the first invalid entry, {@link Index#NULL} if none was found */
    private final long firstInvalidIndex;

    /**
     * Constructor with the findings of the recovery scan.
     *
     * @param message           the detail message
     * @param durableIndex      the durable index, {@link Index#NULL} if no entry is durable
     * @param endIndex          the index after the last entry with a header
     * @param invalidEntries    the number of invalid entries
     * @param firstInvalidIndex the index of the first invalid entry, {@link Index#NULL} if all entries are valid but
     *                          could not be checked, as the queue has no checksums
     */
    public RecoveryRequiredException(final String message,
                                     final long durableIndex,
                                     final long endIndex,
                                     final long invalidEntries,
                                     final long firstInvalidIndex) {
        super(message);
        this.durableIndex = durableIndex;
        this.endIndex = endIndex;
        this.invalidEntries = invalidEntries;
        this.firstInvalidIndex = firstInvalidIndex;
    }

    /**
     * Returns the durable index: the entries up to it are on disk and valid.
     *
     * @return the durable index, {@link Index#NULL} if no entry is durable
     */
    public long durableIndex() {
        return durableIndex;
    }

    /**
     * Returns the index after the last entry with a header.
     *
     * @return the end index
     */
    public long endIndex() {
        return endIndex;
    }

    /**
     * Returns the number of invalid entries found.
     *
     * @return the number of invalid entries
     */
    public long invalidEntries() {
        return invalidEntries;
    }

    /**
     * Returns the index of the first invalid entry.
     *
     * @return the index of the first invalid entry, {@link Index#NULL} if none was found, as the queue has no
     *         checksums, so that the entries after the durable index could not be checked
     */
    public long firstInvalidIndex() {
        return firstInvalidIndex;
    }
}
