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

    private static final long HEADER = Headers.header(3, 1024);
    private static final long OTHER_HEADER = Headers.header(3, 2048);

    private final MutableMemoryBuffer buffer = MemoryBuffers.allocateDirect(256);
    private final EntryHeaderFlyweight entryHeader = new EntryHeaderFlyweight();

    @Test
    void storedChecksumMatchesComputedChecksumOfIntactEntry() {
        final int checksum = appendEntry("some entry data");
        entryHeader.wrap(buffer, 7, HEADER);

        assertEquals(7, entryHeader.index());
        assertEquals("some entry data".length(), entryHeader.length());
        assertEquals(checksum, entryHeader.storedChecksum());
        assertEquals(checksum, entryHeader.computeChecksum());
    }

    @Test
    void computedChecksumDiffersForCorruptDataLengthOrHeader() {
        final int checksum = appendEntry("some entry data");

        buffer.putByte(EntryHeaderFlyweight.OFFSET_PAYLOAD + 3, (byte) 'X');
        entryHeader.wrap(buffer, 7, HEADER);
        assertNotEquals(checksum, entryHeader.computeChecksum(), "corrupt data");

        appendEntry("some entry data");
        buffer.putInt(EntryHeaderFlyweight.OFFSET_LENGTH, "some entry".length());
        entryHeader.wrap(buffer, 7, HEADER);
        assertNotEquals(checksum, entryHeader.computeChecksum(), "corrupt length");

        appendEntry("some entry data");
        entryHeader.wrap(buffer, 7, OTHER_HEADER);
        assertNotEquals(checksum, entryHeader.computeChecksum(), "header pointing to another entry's payload");
    }

    @Test
    void emptyEntryChecksumIsNonZeroAndDependsOnHeader() {
        final int checksum = appendEntry("");
        final int otherChecksum = EntryHeaderFlyweight.checksum(buffer, 0, OTHER_HEADER);

        assertNotEquals(0, checksum);
        assertNotEquals(0, otherChecksum);
        assertNotEquals(checksum, otherChecksum);
    }

    @Test
    void lostEntryWithZeroLengthAndChecksumNeverMatches() {
        //persisted header, zero-filled payload: length 0 and checksum 0
        for (final long header : new long[]{HEADER, OTHER_HEADER, 0xffff_ffffL, -1L, 0xffff_ffff_0000_0000L}) {
            entryHeader.wrap(buffer, 7, header);
            assertEquals(0, entryHeader.storedChecksum());
            assertNotEquals(0, entryHeader.computeChecksum(), () -> "header " + Long.toHexString(header));
        }
    }

    @Test
    void unwrappedOrCorruptEntryReturnsZeros() {
        entryHeader.unwrap();
        assertEquals(Index.NULL, entryHeader.index());
        assertEquals(0, entryHeader.length());
        assertEquals(0, entryHeader.storedChecksum());
        assertEquals(0, entryHeader.computeChecksum());

        buffer.putInt(EntryHeaderFlyweight.OFFSET_LENGTH, Integer.MAX_VALUE);
        entryHeader.wrap(buffer, 7, HEADER);
        assertEquals(0, entryHeader.computeChecksum(), "length beyond buffer");
    }

    /** Writes the entry with {@link #HEADER} at the buffer start as the appender does, returning its checksum */
    private int appendEntry(final String data) {
        buffer.setMemory(0, buffer.capacity(), (byte) 0);
        final int length = buffer.putTextLatin1(EntryHeader.HEADER_LENGTH, data);
        final int checksum = EntryHeaderFlyweight.checksum(buffer, length, HEADER);
        buffer.putInt(EntryHeaderFlyweight.OFFSET_LENGTH, length);
        buffer.putInt(EntryHeaderFlyweight.OFFSET_CHECKSUM, checksum);
        return checksum;
    }
}
