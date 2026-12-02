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

import org.tools4j.mmap.core.buffer.Checksums;
import org.tools4j.mmap.core.buffer.MemoryBuffer;
import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.queue.api.EntryHeader;
import org.tools4j.mmap.queue.api.Index;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.queue.impl.Headers.NULL_HEADER;

/**
 * The {@link EntryHeader} of an entry, wrapping the payload buffer positioned at the entry start, where the data
 * length and the stored checksum precede the entry data. Reads are bounds checked against the buffer, so that an
 * unwrapped header, or a corrupt length, returns zeros instead of throwing or reading beyond the buffer.
 */
class EntryHeaderFlyweight implements EntryHeader {
    static final int OFFSET_LENGTH      = 0;
    static final int OFFSET_CHECKSUM    = OFFSET_LENGTH + Integer.BYTES;
    static final int OFFSET_PAYLOAD     = OFFSET_CHECKSUM + Integer.BYTES;
    static {
        //noinspection ConstantValue
        assert OFFSET_PAYLOAD == HEADER_LENGTH : "header fields must fill the header";
    }

    private MemoryBuffer buffer = MemoryBuffers.EMPTY;
    private long index = Index.NULL;
    private long header = NULL_HEADER;

    /**
     * Returns the checksum of an entry, the CRC-32C of its data, the same for the appender and all readers.
     * <p>
     * The checksum starts from a value derived from the data length and the header word of the entry, so that it
     * also covers the length and binds the entry to its header: a header pointing to the wrong payload fails the
     * check, also for empty entries. The start value always has bit 31 set, so that it is never zero: the checksum
     * of an empty entry is its start value, and a lost entry, whose header was persisted but not its zero-filled
     * payload, reads as length 0 and checksum 0, which never matches.
     *
     * @param buffer the payload buffer, positioned at the entry start
     * @param length the data length
     * @param header the header word of the entry, as appended to the header file, never {@link Headers#NULL_HEADER}
     * @return the checksum
     */
    static int checksum(final MemoryBuffer buffer, final int length, final long header) {
        final int start = Integer.MIN_VALUE | (~length ^ Long.hashCode(header));
        return Checksums.crc32c(start, buffer, OFFSET_PAYLOAD, length);
    }

    void wrap(final MemoryBuffer buffer, final long index, final long header) {
        this.buffer = requireNonNull(buffer);
        this.index = index;
        this.header = header;
    }

    void unwrap() {
        buffer = MemoryBuffers.EMPTY;
        index = Index.NULL;
        header = NULL_HEADER;
    }

    @Override
    public long index() {
        return index;
    }

    @Override
    public int storedChecksum() {
        return valid(OFFSET_CHECKSUM, Integer.BYTES) ? buffer.getInt(OFFSET_CHECKSUM) : 0;
    }

    MemoryBuffer buffer() {
        return buffer;
    }

    int length() {
        return valid(OFFSET_LENGTH, Integer.BYTES) ? buffer.getInt(OFFSET_LENGTH) : 0;
    }

    @Override
    public int computeChecksum() {
        final int length = length();
        return header != NULL_HEADER && valid(OFFSET_PAYLOAD, length) ? checksum(buffer, length, header) : 0;
    }

    private boolean valid(final int offset, final int length) {
        //written as a difference, as the sum of a corrupt length and the offset may overflow
        return length >= 0 && length <= buffer.capacity() - offset;
    }

    @Override
    public String toString() {
        return toString("EntryHeaderFlyweight:");
    }

    String toString(final String prefix) {
        return prefix +
                "index=" + index +
                "|length=" + length() +
                "|checksum=" + storedChecksum();
    }
}
