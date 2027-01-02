/*
 * The MIT License (MIT)
 *
 * Copyright (c) 2016-2027 tools4j.org (Marco Terzer, Anton Anufriev)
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

import org.tools4j.mmap.queue.config.ChecksumMode;
import org.tools4j.mmap.queue.config.QueueLayoutConfig;
import org.tools4j.mmap.queue.config.SyncMode;

/**
 * A flag of the {@linkplain QueueMetaFile queue meta file}, a bit of its flags value: the layout flags, part of the
 * {@link QueueLayoutConfig queue layout}, and the flags of a change in progress, compacting and repairing, which are
 * not, and which make the queue unusable, also by library versions not knowing them, until the change is complete.
 * A new layout flag needs no format version bump, as unknown bits are rejected.
 */
enum QueueMetaFlag {
    EXPAND_HEADER_FILE(0),
    EXPAND_PAYLOAD_FILES(1),
    ROLL_HEADER_FILE(2),
    ROLL_PAYLOAD_FILES(3),
    SYNC(4),
    CHECKSUMS(5),
    PAYLOAD_OVERLAP(6),
    COMPACTING(30),
    REPAIRING(31);

    /** The bits of all layout flags */
    static final int LAYOUT_MASK = (1 << 7) - 1;
    /** The bits of all flags, the layout flags and those of a change in progress */
    static final int KNOWN_MASK = LAYOUT_MASK | 1 << 30 | 1 << 31;

    private final int mask;

    QueueMetaFlag(final int bit) {
        this.mask = 1 << bit;
    }

    /**
     * Returns the bit of this flag.
     *
     * @return the flags value with only this flag set
     */
    int mask() {
        return mask;
    }

    /**
     * Returns whether this flag is set in the given flags value.
     *
     * @param flags the flags value
     * @return true if set
     */
    boolean isSet(final int flags) {
        return (flags & mask) != 0;
    }

    /**
     * Returns the layout flags of the given layout, whose sync and checksum modes are resolved.
     *
     * @param layout the layout
     * @return the flags value with the layout flags of the layout set
     */
    static int layoutFlags(final QueueLayoutConfig layout) {
        return (layout.expandHeaderFile() ? EXPAND_HEADER_FILE.mask : 0)
                | (layout.expandPayloadFiles() ? EXPAND_PAYLOAD_FILES.mask : 0)
                | (layout.rollHeaderFile() ? ROLL_HEADER_FILE.mask : 0)
                | (layout.rollPayloadFiles() ? ROLL_PAYLOAD_FILES.mask : 0)
                | (layout.syncMode() == SyncMode.ON ? SYNC.mask : 0)
                | (layout.checksumMode() == ChecksumMode.ON ? CHECKSUMS.mask : 0)
                | (layout.payloadOverlap() ? PAYLOAD_OVERLAP.mask : 0);
    }
}
