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
package org.tools4j.mmap.core.buffer;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.ByteBuffer;
import java.util.Random;
import java.util.function.IntFunction;
import java.util.zip.CRC32;
import java.util.zip.CRC32C;
import java.util.zip.Checksum;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Unit test for {@link Checksums}.
 */
class ChecksumsTest {

    private static final int CAPACITY = 4096 + 13;
    private static final int[] LENGTHS = {0, 1, 3, 4, 7, 8, 15, 16, 31, 63, 64, 65, 255, 256, 1000, 4096};

    enum Memory {
        HEAP(MemoryBuffers::allocateHeap),
        DIRECT(MemoryBuffers::allocateDirect),
        BYTE_ARRAY_RANGE(capacity -> {
            final MemoryBufferFlyweight buffer = MemoryBuffers.flyweight();
            buffer.wrap(new byte[capacity + 5], 3, capacity);
            return buffer;
        }),
        DIRECT_BYTE_BUFFER_RANGE(capacity -> {
            final MemoryBufferFlyweight buffer = MemoryBuffers.flyweight();
            buffer.wrap(ByteBuffer.allocateDirect(capacity + 8), 5, capacity);
            return buffer;
        });

        final IntFunction<MutableMemoryBuffer> factory;

        Memory(final IntFunction<MutableMemoryBuffer> factory) {
            this.factory = factory;
        }

        /** A buffer with the random bytes written into {@code bytes} */
        MemoryBuffer randomBuffer(final byte[] bytes) {
            new Random(42).nextBytes(bytes);
            final MutableMemoryBuffer buffer = factory.apply(bytes.length);
            buffer.putBytes(0, bytes);
            return buffer;
        }
    }

    @ParameterizedTest
    @EnumSource(Memory.class)
    void crc32MatchesJdk(final Memory memory) {
        final byte[] bytes = new byte[CAPACITY];
        final MemoryBuffer buffer = memory.randomBuffer(bytes);
        for (final int offset : new int[]{0, 1, 4, 13}) {
            for (final int length : LENGTHS) {
                assertEquals(jdk(new CRC32(), bytes, offset, length), Checksums.crc32(buffer, offset, length),
                        () -> "offset=" + offset + ", length=" + length);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Memory.class)
    void crc32cMatchesJdk(final Memory memory) {
        final byte[] bytes = new byte[CAPACITY];
        final MemoryBuffer buffer = memory.randomBuffer(bytes);
        for (final int offset : new int[]{0, 1, 4, 13}) {
            for (final int length : LENGTHS) {
                assertEquals(jdk(new CRC32C(), bytes, offset, length), Checksums.crc32c(buffer, offset, length),
                        () -> "offset=" + offset + ", length=" + length);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Memory.class)
    void chainingSkipsBytesBetweenRanges(final Memory memory) {
        final byte[] bytes = new byte[CAPACITY];
        final MemoryBuffer buffer = memory.randomBuffer(bytes);
        final CRC32 crc32 = new CRC32();
        final CRC32C crc32c = new CRC32C();
        crc32.update(bytes, 0, 4);
        crc32.update(bytes, 8, 100);
        crc32c.update(bytes, 0, 4);
        crc32c.update(bytes, 8, 100);

        assertEquals((int) crc32.getValue(), Checksums.crc32(Checksums.crc32(buffer, 0, 4), buffer, 8, 100));
        assertEquals((int) crc32c.getValue(), Checksums.crc32c(Checksums.crc32c(buffer, 0, 4), buffer, 8, 100));
    }

    @ParameterizedTest
    @EnumSource(Memory.class)
    void rangeOutOfBoundsThrows(final Memory memory) {
        final MemoryBuffer buffer = memory.randomBuffer(new byte[CAPACITY]);
        assertThrows(IndexOutOfBoundsException.class, () -> Checksums.crc32(buffer, -1, 1));
        assertThrows(IndexOutOfBoundsException.class, () -> Checksums.crc32(buffer, 0, -1));
        assertThrows(IndexOutOfBoundsException.class, () -> Checksums.crc32(buffer, 1, CAPACITY));
        assertThrows(IndexOutOfBoundsException.class, () -> Checksums.crc32c(buffer, -1, 1));
        assertThrows(IndexOutOfBoundsException.class, () -> Checksums.crc32c(buffer, 0, -1));
        assertThrows(IndexOutOfBoundsException.class, () -> Checksums.crc32c(buffer, 1, CAPACITY));
        assertThrows(IndexOutOfBoundsException.class, () -> Checksums.crc32c(buffer, CAPACITY, Integer.MAX_VALUE));
    }

    private static int jdk(final Checksum checksum, final byte[] bytes, final int offset, final int length) {
        checksum.update(bytes, offset, length);
        return (int) checksum.getValue();
    }
}
