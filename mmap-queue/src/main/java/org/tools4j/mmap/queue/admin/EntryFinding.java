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
package org.tools4j.mmap.queue.admin;

/**
 * What the repair of a queue found for an entry it passes to a {@link RepairDecider}: why the entry is invalid, or
 * that it cannot be checked.
 */
public enum EntryFinding {
    /** The header of the entry is missing while the header of a later entry is not: there is no entry to keep */
    GAP,
    /** The payload of the entry is missing, its file missing or ending before it, for instance in a copy */
    MISSING_PAYLOAD,
    /** The data length stored with the entry is invalid, as in a torn payload */
    INVALID_LENGTH,
    /** The checksum stored with the entry differs from the one computed: its data, or its length, may be torn */
    CHECKSUM,
    /**
     * The entry follows the durable index of a queue that syncs but has no checksums, so that a torn payload with a
     * valid length cannot be detected: whether it is valid is up to the decider.
     */
    UNCHECKED;

    /**
     * Returns whether the entry can be kept, which needs its data: true for {@link #CHECKSUM} and {@link #UNCHECKED}.
     *
     * @return true if the entry has data that can be kept
     */
    public boolean keepable() {
        return this == CHECKSUM || this == UNCHECKED;
    }
}
