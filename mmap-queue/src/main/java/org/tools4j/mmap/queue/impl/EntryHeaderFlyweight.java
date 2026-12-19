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
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;
import org.tools4j.mmap.queue.api.EntryHeader;
import org.tools4j.mmap.queue.api.Index;

import static java.util.Objects.requireNonNull;
/**
 * The {@link EntryHeader} of an entry, wrapping the payload buffer positioned at the entry start, where the data
 * length and the stored checksum precede the entry data. Reads are bounds checked against the buffer, so that an
 * unwrapped header, or a corrupt length, returns zeros instead of throwing or reading beyond the buffer, as do the
 * checksums of a queue without checksums; an entry with a corrupt length has no data.
 * <p>
 * Allocates an 8-byte direct buffer on creation, once per reader, for {@linkplain #checksum(int, long,
 * MutableMemoryBuffer, int) computing checksums} through the JIT compiler's intrinsic.
 */
class EntryHeaderFlyweight implements EntryHeader {
    static final int OFFSET_LENGTH      = 0;
    static final int OFFSET_CHECKSUM    = OFFSET_LENGTH + Integer.BYTES;
    static final int OFFSET_PAYLOAD     = OFFSET_CHECKSUM + Integer.BYTES;
    static {
        //noinspection ConstantValue
        assert OFFSET_PAYLOAD == HEADER_LENGTH : "header fields must fill the header";
    }

    private final MutableMemoryBuffer indexBuffer = MemoryBuffers.allocateDirect(Long.BYTES);
    private MemoryBuffer buffer = MemoryBuffers.EMPTY;
    private long index = Index.NULL;
    private boolean checksums;

    /**
     * Returns the data length of the entry at the buffer start if it is valid: not negative, no more than the max entry
     * length, and within the buffer.
     *
     * @param buffer         the payload buffer, positioned at the entry start
     * @param maxEntryLength the max entry length of the queue
     * @return the data length, or -1 if it is invalid
     */
    static int validLength(final MemoryBuffer buffer, final int maxEntryLength) {
        final int length = buffer.getInt(OFFSET_LENGTH);
        return length >= 0 && length <= Math.min(maxEntryLength, buffer.capacity() - HEADER_LENGTH) ? length : -1;
    }

    /**
     * Returns the checksum of the entry data, the CRC-32C of the data starting from the data length, so that it also
     * covers the length: the first part of the {@linkplain #checksum(int, long, MutableMemoryBuffer, int) entry
     * checksum}, which the appender
     * computes once, before the index of the entry is known.
     *
     * @param buffer the payload buffer, positioned at the entry start
     * @param length the data length
     * @return the checksum of the data
     */
    static int dataChecksum(final MemoryBuffer buffer, final int length) {
        return Checksums.crc32c(length, buffer, OFFSET_PAYLOAD, length);
    }

    /**
     * Returns the checksum of an entry, the same for the appender and all readers: the
     * {@linkplain #dataChecksum(MemoryBuffer, int) checksum of the data}, continued with the 8 bytes of the entry
     * index, which are not stored with the entry. The index binds the entry to its header: a header pointing to the
     * payload of another entry fails the check, also for empty entries. As the index is not part of the payload, the
     * checksum stays valid when an entry is moved, e.g. by compaction.
     * <p>
     * The index is written to the given buffer and checksummed there, so that the JIT compiler's CRC intrinsic
     * applies, several times faster than a table lookup per byte. The appender computes the checksum for each index
     * it tries to claim, in the header bytes of the entry, which are private until the CAS claiming the index
     * publishes the entry; the data checksum is computed only once, so that a retry checksums 8 bytes only. Readers
     * use a buffer of their own.
     * <p>
     * The checksum is never zero, a computed zero is replaced by one: a lost entry, whose header was persisted but not
     * its zero-filled payload, reads as length 0 and checksum 0, which never matches.
     *
     * @param dataChecksum the checksum of the entry data
     * @param index the entry index
     * @param indexBuffer the buffer to write the index to, overwriting 8 bytes
     * @param offset the offset in the buffer to write the index at
     * @return the checksum, never zero
     */
    static int checksum(final int dataChecksum, final long index, final MutableMemoryBuffer indexBuffer,
                        final int offset) {
        indexBuffer.putLong(offset, index);
        final int checksum = Checksums.crc32c(dataChecksum, indexBuffer, offset, Long.BYTES);
        return checksum != 0 ? checksum : 1;
    }

    void wrap(final MemoryBuffer buffer, final long index, final boolean checksums) {
        this.buffer = requireNonNull(buffer);
        this.index = index;
        this.checksums = checksums;
    }

    void unwrap() {
        buffer = MemoryBuffers.EMPTY;
        index = Index.NULL;
        checksums = false;
    }

    @Override
    public long index() {
        return index;
    }

    @Override
    public int storedChecksum() {
        return checksums && valid(OFFSET_CHECKSUM, Integer.BYTES) ? buffer.getInt(OFFSET_CHECKSUM) : 0;
    }

    MemoryBuffer buffer() {
        return buffer;
    }

    /**
     * Returns the data length, or zero if the stored length is invalid, negative or beyond the buffer: a corrupt entry
     * is passed on as an entry without data, which fails checksum validation, rather than throwing.
     */
    int length() {
        final int length = storedLength();
        return valid(OFFSET_PAYLOAD, length) ? length : 0;
    }

    private int storedLength() {
        return valid(OFFSET_LENGTH, Integer.BYTES) ? buffer.getInt(OFFSET_LENGTH) : 0;
    }

    @Override
    public int computeChecksum() {
        final int length = storedLength();
        return checksums && index != Index.NULL && valid(OFFSET_PAYLOAD, length) ?
                checksum(dataChecksum(buffer, length), index, indexBuffer, 0) : 0;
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
                "|length=" + storedLength() +
                "|checksum=" + storedChecksum();
    }
}
