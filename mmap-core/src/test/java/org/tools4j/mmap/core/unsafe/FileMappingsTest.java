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
package org.tools4j.mmap.core.unsafe;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.tools4j.mmap.core.buffer.MemoryBufferFlyweight;
import org.tools4j.mmap.core.buffer.MemoryBuffers;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.nio.channels.FileChannel;
import java.nio.channels.FileChannel.MapMode;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit test for {@link FileMappings}.
 */
class FileMappingsTest {

    private static final int LENGTH = Pages.PAGE_SIZE;

    @TempDir
    Path tempDir;

    private Path file() throws IOException {
        final byte[] bytes = new byte[LENGTH];
        bytes[0] = 1;
        return Files.write(tempDir.resolve("channels.map"), bytes);
    }

    private static byte writeAndReadThroughMapping(final Path path, final MapMode mode) throws IOException {
        try (final RandomAccessFile raf = new RandomAccessFile(path.toFile(), "rw");
             final FileChannel channel = raf.getChannel()) {
            final long address = FileMappings.map(channel, mode, 0, LENGTH);
            try {
                final MemoryBufferFlyweight buffer = MemoryBuffers.flyweight();
                buffer.wrap(address, LENGTH);
                buffer.putByte(0, (byte) 2);
                return buffer.getByte(0);
            } finally {
                FileMappings.unmap(address, LENGTH);
            }
        }
    }

    @Test
    void mapAndUnmapCountBytesAndMappings() throws IOException {
        final Path path = file();
        try (final RandomAccessFile raf = new RandomAccessFile(path.toFile(), "rw");
             final FileChannel channel = raf.getChannel()) {
            final long bytes = FileMappings.mappedBytes();
            final long count = FileMappings.mappingCount();
            final long address = FileMappings.map(channel, MapMode.READ_WRITE, 0, LENGTH);
            assertEquals(bytes + LENGTH, FileMappings.mappedBytes());
            assertEquals(count + 1, FileMappings.mappingCount());
            FileMappings.unmap(address, LENGTH);
            assertEquals(bytes, FileMappings.mappedBytes());
            assertEquals(count, FileMappings.mappingCount());
        }
    }

    @Test
    void failedMapCountsNothing() throws IOException {
        final Path path = file();
        try (final RandomAccessFile raf = new RandomAccessFile(path.toFile(), "r");
             final FileChannel channel = raf.getChannel()) {
            final long bytes = FileMappings.mappedBytes();
            final long count = FileMappings.mappingCount();
            assertThrows(UncheckedIOException.class, () -> FileMappings.map(channel, MapMode.READ_WRITE, 0, LENGTH));
            assertEquals(bytes, FileMappings.mappedBytes());
            assertEquals(count, FileMappings.mappingCount());
        }
    }

    @Test
    void readWriteMappingWritesToFile() throws IOException {
        final Path path = file();
        assertEquals(2, writeAndReadThroughMapping(path, MapMode.READ_WRITE));
        assertEquals(2, Files.readAllBytes(path)[0]);
    }

    @Test
    void syncWritesModifiedRangeAnywhereInMapping() throws IOException {
        final Path path = file();
        try (final RandomAccessFile raf = new RandomAccessFile(path.toFile(), "rw");
             final FileChannel channel = raf.getChannel()) {
            raf.setLength(2L * LENGTH);
            final long address = FileMappings.map(channel, MapMode.READ_WRITE, 0, 2L * LENGTH);
            try {
                final MemoryBufferFlyweight buffer = MemoryBuffers.flyweight();
                buffer.wrap(address, 2 * LENGTH);
                buffer.putByte(LENGTH - 1, (byte) 3);
                buffer.putByte(LENGTH, (byte) 4);
                //unaligned, spanning both pages
                FileMappings.sync(channel, address + LENGTH - 1, 2);
                FileMappings.sync(channel, address, 2L * LENGTH);
                FileMappings.sync(channel, address + 7, 0);
            } finally {
                FileMappings.unmap(address, 2L * LENGTH);
            }
        }
        final byte[] content = Files.readAllBytes(path);
        assertEquals(3, content[LENGTH - 1]);
        assertEquals(4, content[LENGTH]);
    }

    @Test
    void syncOfReadOnlyMappingSucceeds() throws IOException {
        final Path path = file();
        try (final RandomAccessFile raf = new RandomAccessFile(path.toFile(), "r");
             final FileChannel channel = raf.getChannel()) {
            final long address = FileMappings.map(channel, MapMode.READ_ONLY, 0, LENGTH);
            try {
                FileMappings.sync(channel, address, LENGTH);
            } finally {
                FileMappings.unmap(address, LENGTH);
            }
        }
    }

    @Test
    void syncAllocatesNothing() throws IOException {
        final com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();//guaranteed on HotSpot
        final Path path = file();
        try (final RandomAccessFile raf = new RandomAccessFile(path.toFile(), "rw");
             final FileChannel channel = raf.getChannel()) {
            final long address = FileMappings.map(channel, MapMode.READ_WRITE, 0, LENGTH);
            try {
                final int cycles = 1000;
                for (int i = 0; i < cycles; i++) {
                    FileMappings.sync(channel, address, LENGTH);
                }
                final long before = threads.getCurrentThreadAllocatedBytes();
                for (int i = 0; i < cycles; i++) {
                    FileMappings.sync(channel, address, LENGTH);
                }
                final long allocated = threads.getCurrentThreadAllocatedBytes() - before;
                //NOTE: tolerate sporadic bytes as in LockFileTest.lockAndUnlockAllocateNothing
                assertTrue(allocated < cycles, "allocated " + allocated + " bytes in " + cycles + " cycles");
            } finally {
                FileMappings.unmap(address, LENGTH);
            }
        }
    }

    @Test
    void privateMappingIsCopyOnWrite() throws IOException {
        final Path path = file();
        assertEquals(2, writeAndReadThroughMapping(path, MapMode.PRIVATE));
        assertEquals(1, Files.readAllBytes(path)[0], "private mapping does not write through to the file");
    }
}
