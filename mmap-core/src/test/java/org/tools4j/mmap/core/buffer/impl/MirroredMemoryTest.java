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
package org.tools4j.mmap.core.buffer.impl;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tools4j.mmap.core.buffer.MemoryBinding;
import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;
import org.tools4j.mmap.core.unsafe.FileMappings;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Unit test for {@link MemoryBuffers#mirrored(int, int)}, implemented by {@link MemoryBufferImpl} and
 * {@link MirroredMemory}.
 */
class MirroredMemoryTest {

    private static final boolean SUPPORTED = MemoryBuffers.mirroringSupported();
    private static final int SIZE = SUPPORTED ? MemoryBuffers.mirrorGranularity() : 4096;
    private static final long MAX_WAIT_NANOS = TimeUnit.SECONDS.toNanos(10);

    private long mappingCount;
    private long mappedBytes;

    @BeforeEach
    void recordMappings() {
        mappingCount = FileMappings.mappingCount();
        mappedBytes = FileMappings.mappedBytes();
    }

    @AfterEach
    void awaitUnmappedOnceUnreferenced() throws InterruptedException {
        final long deadline = System.nanoTime() + MAX_WAIT_NANOS;
        while (FileMappings.mappingCount() != mappingCount && System.nanoTime() - deadline < 0) {
            System.gc();
            Thread.sleep(50);
        }
        assertEquals(mappingCount, FileMappings.mappingCount(), "mappings");
        assertEquals(mappedBytes, FileMappings.mappedBytes(), "mapped bytes");
    }

    @Test
    void memoryRepeatsEverySize() {
        assumeTrue(SUPPORTED);
        final MutableMemoryBuffer buffer = MemoryBuffers.mirrored(SIZE, 3);

        assertEquals(3 * SIZE, buffer.capacity());
        assertEquals(MemoryBinding.FIXED, buffer.binding());
        assertEquals(0, buffer.address() % SIZE);
        assertEquals(mappingCount + 1, FileMappings.mappingCount());
        assertEquals(mappedBytes + 3L * SIZE, FileMappings.mappedBytes());
        assertEquals(0, buffer.getLong(0));
        assertEquals(0, buffer.getLong(3 * SIZE - Long.BYTES));

        buffer.putLong(8, 42);
        assertEquals(42, buffer.getLong(SIZE + 8));
        assertEquals(42, buffer.getLong(2 * SIZE + 8));

        //running over the end of the first copy continues at the start of the memory
        buffer.putLong(SIZE - 4, 0x11223344_55667788L);
        assertEquals(0x11223344, buffer.getInt(0));
        assertEquals(0x11223344_55667788L, buffer.getLong(2 * SIZE - 4));

        assertTrue(buffer.compareAndSetLong(SIZE + 16, 0, 5));
        assertEquals(5, buffer.getLongVolatile(16));
    }

    @Test
    void sliceKeepsMemoryMapped() throws InterruptedException {
        assumeTrue(SUPPORTED);
        final MutableMemoryBuffer slice = MemoryBuffers.slice(MemoryBuffers.mirrored(SIZE, 2), SIZE - 8, 16);
        for (int i = 0; i < 2; i++) {
            System.gc();
            Thread.sleep(50);
        }
        assertEquals(mappingCount + 1, FileMappings.mappingCount());

        slice.putLong(4, 0x11223344_55667788L);
        assertEquals(0x11223344_55667788L, slice.getLong(4));
    }

    @Test
    void invalidSizeOrCopiesAreRejected() {
        assumeTrue(SUPPORTED);
        assertThrows(IllegalArgumentException.class, () -> MemoryBuffers.mirrored(0, 2));
        assertThrows(IllegalArgumentException.class, () -> MemoryBuffers.mirrored(SIZE + 8, 2));
        assertThrows(IllegalArgumentException.class, () -> MemoryBuffers.mirrored(SIZE, 0));
        assertThrows(IllegalArgumentException.class,
                () -> MemoryBuffers.mirrored(SIZE, Integer.MAX_VALUE / SIZE + 1));
    }

    @Test
    void mirroringWithoutSupportThrows() {
        assumeFalse(SUPPORTED);
        assertThrows(UnsupportedOperationException.class, MemoryBuffers::mirrorGranularity);
        assertThrows(UnsupportedOperationException.class, () -> MemoryBuffers.mirrored(SIZE, 2));
    }
}
