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

import org.junit.jupiter.api.Test;
import org.tools4j.mmap.core.buffer.Checksums;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;
import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.queue.api.EntryHeader;
import org.tools4j.mmap.queue.api.Index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Unit test for {@link EntryHeaderFlyweight}.
 */
class EntryHeaderFlyweightTest {

    private static final long INDEX = 7;
    private static final long OTHER_INDEX = 8;
    /** An index whose CRC-32C is zero, so that the checksum of an empty entry with this index is computed as zero */
    private static final long ZERO_CRC_INDEX = 0xdfb7_efedL;

    private final MutableMemoryBuffer buffer = MemoryBuffers.allocateDirect(256);
    private final EntryHeaderFlyweight entryHeader = new EntryHeaderFlyweight();

    @Test
    void storedChecksumMatchesComputedChecksumOfIntactEntry() {
        final int checksum = appendEntry("some entry data");
        entryHeader.wrap(buffer, INDEX, true);

        assertEquals(INDEX, entryHeader.index());
        assertEquals("some entry data".length(), entryHeader.length());
        assertEquals(checksum, entryHeader.storedChecksum());
        assertEquals(checksum, entryHeader.computeChecksum());
    }

    @Test
    void computedChecksumDiffersForCorruptDataLengthOrIndex() {
        final int checksum = appendEntry("some entry data");

        buffer.putByte(EntryHeaderFlyweight.OFFSET_PAYLOAD + 3, (byte) 'X');
        entryHeader.wrap(buffer, INDEX, true);
        assertNotEquals(checksum, entryHeader.computeChecksum(), "corrupt data");

        appendEntry("some entry data");
        buffer.putInt(EntryHeaderFlyweight.OFFSET_LENGTH, "some entry".length());
        entryHeader.wrap(buffer, INDEX, true);
        assertNotEquals(checksum, entryHeader.computeChecksum(), "corrupt length");

        appendEntry("some entry data");
        entryHeader.wrap(buffer, OTHER_INDEX, true);
        assertNotEquals(checksum, entryHeader.computeChecksum(), "header of another index pointing to the entry");
    }

    @Test
    void emptyEntryChecksumIsNonZeroAndDependsOnIndex() {
        final int checksum = appendEntry("");
        final int otherChecksum = EntryHeaderFlyweight.checksum(EntryHeaderFlyweight.dataChecksum(buffer, 0),
                OTHER_INDEX, MemoryBuffers.allocateDirect(Long.BYTES), 0);

        assertNotEquals(0, checksum);
        assertNotEquals(0, otherChecksum);
        assertNotEquals(checksum, otherChecksum);
    }

    @Test
    void lostEntryWithZeroLengthAndChecksumNeverMatches() {
        //persisted header, zero-filled payload: length 0 and checksum 0
        final MutableMemoryBuffer indexBuffer = MemoryBuffers.allocateDirect(Long.BYTES);
        indexBuffer.putLong(0, ZERO_CRC_INDEX);
        assertEquals(0, Checksums.crc32c(indexBuffer, 0, Long.BYTES), "CRC-32C of the index");
        for (final long index : new long[]{0, INDEX, ZERO_CRC_INDEX, Integer.MAX_VALUE, Index.MAX}) {
            entryHeader.wrap(buffer, index, true);
            assertEquals(0, entryHeader.storedChecksum());
            assertNotEquals(0, entryHeader.computeChecksum(), () -> "index " + index);
        }
    }

    @Test
    void checksumsAreZeroWithoutChecksums() {
        appendEntry("some entry data");
        entryHeader.wrap(buffer, INDEX, false);

        assertEquals(INDEX, entryHeader.index());
        assertEquals("some entry data".length(), entryHeader.length());
        assertEquals(0, entryHeader.storedChecksum());
        assertEquals(0, entryHeader.computeChecksum());
    }

    @Test
    void unwrappedOrCorruptEntryReturnsZeros() {
        entryHeader.unwrap();
        assertEquals(Index.NULL, entryHeader.index());
        assertEquals(0, entryHeader.length());
        assertEquals(0, entryHeader.storedChecksum());
        assertEquals(0, entryHeader.computeChecksum());

        for (final int length : new int[]{Integer.MAX_VALUE, buffer.capacity() - 7, -1}) {
            buffer.putInt(EntryHeaderFlyweight.OFFSET_LENGTH, length);
            entryHeader.wrap(buffer, INDEX, true);
            assertEquals(0, entryHeader.length(), () -> "length " + length);
            assertEquals(0, entryHeader.computeChecksum(), () -> "length " + length);
        }
        buffer.putInt(EntryHeaderFlyweight.OFFSET_LENGTH, buffer.capacity() - 8);
        entryHeader.wrap(buffer, INDEX, true);
        assertEquals(buffer.capacity() - 8, entryHeader.length(), "length up to the buffer end");
    }

    /** Writes the entry with {@link #INDEX} at the buffer start as the appender does, returning its checksum */
    private int appendEntry(final String data) {
        buffer.setMemory(0, buffer.capacity(), (byte) 0);
        final int length = buffer.putTextLatin1(EntryHeader.HEADER_LENGTH, data);
        final int checksum = EntryHeaderFlyweight.checksum(EntryHeaderFlyweight.dataChecksum(buffer, length), INDEX,
                buffer, EntryHeaderFlyweight.OFFSET_LENGTH);
        buffer.putInt(EntryHeaderFlyweight.OFFSET_LENGTH, length);
        buffer.putInt(EntryHeaderFlyweight.OFFSET_CHECKSUM, checksum);
        return checksum;
    }
}
