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

import org.junit.jupiter.api.Test;
import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;
import org.tools4j.mmap.core.concurrent.AtomicIdBitSet;
import org.tools4j.mmap.queue.config.ChecksumMode;
import org.tools4j.mmap.queue.config.QueueLayoutConfig;
import org.tools4j.mmap.queue.config.SyncMode;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit test for {@link QueueMetaFormat} and {@link QueueMetaFlag}.
 */
class QueueMetaFormatTest {

    private static final QueueLayoutConfig LAYOUT = new QueueLayoutConfigImpl(1 << 16, 1 << 20, true,
            1L << 16, 1L << 30, 1L << 20, 1L << 40, true, false, true, false, SyncMode.ON, ChecksumMode.OFF);

    @Test
    void roundTripsAllFields() {
        final MutableMemoryBuffer buffer = MemoryBuffers.allocateHeap(QueueMetaFormat.LENGTH);
        final QueueMetaFormat format = new QueueMetaFormat(buffer);
        assertEquals(QueueMetaFormat.NO_MAGIC, format.magic());

        assertFalse(format.isChecksumValid(), "nothing written");
        format.putLayout(LAYOUT, QueueMetaFlag.REPAIRING.mask());
        assertTrue(format.isChecksumValid());
        format.putMagic();
        assertTrue(format.isChecksumValid(), "magic not covered");

        assertEquals(QueueMetaFormat.MAGIC, format.magic());
        assertEquals(QueueMetaFormat.VERSION, format.version());
        assertEquals(LAYOUT, format.layout());
        assertTrue(format.isSet(QueueMetaFlag.REPAIRING));
        assertFalse(format.isSet(QueueMetaFlag.COMPACTING));
        assertEquals(QueueMetaFlag.EXPAND_HEADER_FILE.mask() | QueueMetaFlag.ROLL_HEADER_FILE.mask() |
                QueueMetaFlag.SYNC.mask() | QueueMetaFlag.PAYLOAD_OVERLAP.mask() | QueueMetaFlag.REPAIRING.mask(),
                format.flags());

        format.putLayout(LAYOUT, 0);
        assertFalse(format.isSet(QueueMetaFlag.REPAIRING), "cleared");
        assertEquals(LAYOUT, new QueueMetaFormat(buffer).layout(), "read through another instance");
        assertTrue(format.isChecksumValid(), "after rewriting");

        format.appenderIds().putByte(0, (byte) 1);
        assertTrue(format.isChecksumValid(), "appender IDs not covered");
        buffer.putByte(59, (byte) (buffer.getByte(59) ^ 1));
        assertFalse(format.isChecksumValid(), "layout covered");
    }

    @Test
    void appenderIdsAreBytesAfterLayout() {
        final MutableMemoryBuffer buffer = MemoryBuffers.allocateHeap(QueueMetaFormat.LENGTH);
        final QueueMetaFormat format = new QueueMetaFormat(buffer);
        format.putLayout(LAYOUT, 0);
        final AtomicIdBitSet ids = new AtomicIdBitSet(format.appenderIds(), Headers.MAX_APPENDERS);
        assertEquals(QueueMetaFormat.APPENDER_IDS_LENGTH, format.appenderIds().capacity());

        assertEquals(0, ids.acquire());
        assertEquals(1, ids.acquire());

        assertEquals(3, buffer.getByte(QueueMetaFormat.APPENDER_IDS_OFFSET));
        assertArrayEquals(new int[] {0, 1}, AtomicIdBitSet.acquiredIds(format.appenderIds(), Headers.MAX_APPENDERS));
        assertEquals(LAYOUT, format.layout(), "layout unchanged");
        format.putLayout(LAYOUT, QueueMetaFlag.COMPACTING.mask());
        assertEquals(2, ids.acquired(), "IDs unchanged");
    }

    @Test
    void bufferTooSmallIsRejected() {
        final MutableMemoryBuffer buffer = MemoryBuffers.allocateHeap(QueueMetaFormat.LENGTH - 8);
        assertThrows(IllegalArgumentException.class, () -> new QueueMetaFormat(buffer));
    }

    @Test
    void flagsHaveDistinctBitsWithinKnownMask() {
        int all = 0;
        for (final QueueMetaFlag flag : QueueMetaFlag.values()) {
            assertEquals(1, Integer.bitCount(flag.mask()), flag.name());
            assertEquals(0, all & flag.mask(), flag.name());
            all |= flag.mask();
        }
        assertEquals(QueueMetaFlag.KNOWN_MASK, all);
        assertEquals(QueueMetaFlag.LAYOUT_MASK,
                QueueMetaFlag.KNOWN_MASK & ~(QueueMetaFlag.COMPACTING.mask() | QueueMetaFlag.REPAIRING.mask()));
    }
}
