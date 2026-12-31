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
import org.tools4j.mmap.core.platform.OS;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.channels.FileChannel.MapMode;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Unit test for {@link ContiguousMappings}.
 */
class ContiguousMappingsTest {

    /** The support in this JVM: tests run with native access enabled */
    private static final ContiguousMappingSupport EXPECTED_SUPPORT = Runtime.version().feature() < 22
            ? ContiguousMappingSupport.JDK_UNSUPPORTED
            : OS.LINUX || OS.MAC || OS.WINDOWS ? ContiguousMappingSupport.SUPPORTED
            : ContiguousMappingSupport.PLATFORM_UNSUPPORTED;
    private static final int EXPECTED_GRANULARITY = OS.WINDOWS ? 64 * 1024 : UnsafeAccess.pageSize();
    private static final int GRANULARITY = EXPECTED_SUPPORT == ContiguousMappingSupport.SUPPORTED
            ? ContiguousMappings.granularity() : EXPECTED_GRANULARITY;
    private static final long SEGMENT_LENGTH = 2L * GRANULARITY;
    private static final long HUGE_PAGE_SIZE = 2L * 1024 * 1024;

    @TempDir
    Path tempDir;

    @Test
    void supportIsAsExpectedForThisPlatformAndJavaVersion() {
        assertEquals(EXPECTED_SUPPORT, ContiguousMappings.support(false));
        assertEquals(EXPECTED_SUPPORT, ContiguousMappings.support(true));
    }

    @Test
    void granularityIsPageSizeOr64KbOnWindows() {
        assumeSupported();
        assertEquals(EXPECTED_GRANULARITY, ContiguousMappings.granularity());
    }

    @Test
    void mappingWithoutSupportThrows() {
        assumeTrue(EXPECTED_SUPPORT != ContiguousMappingSupport.SUPPORTED);
        assertThrows(UnsupportedOperationException.class, ContiguousMappings::granularity);
        assertThrows(UnsupportedOperationException.class, () ->
                ContiguousMappings.mapAnonymous(SEGMENT_LENGTH, 2, GRANULARITY));
    }

    @Test
    void mapsRangesOfTwoFilesContiguouslyReadingAndWritingAcrossTheirBoundary() throws IOException {
        assumeSupported();
        try (final RandomAccessFile first = file("first", 2 * SEGMENT_LENGTH, 1);
             final RandomAccessFile second = file("second", SEGMENT_LENGTH, 2)) {
            final FileChannel[] channels = {first.getChannel(), second.getChannel()};
            final long[] positions = {SEGMENT_LENGTH, 0};
            final long address = ContiguousMappings.map(channels, positions, 2, SEGMENT_LENGTH, MapMode.READ_WRITE,
                    GRANULARITY);
            try {
                final MemoryBufferFlyweight buffer = buffer(address, 2 * SEGMENT_LENGTH);
                final int boundary = (int) SEGMENT_LENGTH;
                assertEquals(longOf(1, 2 * SEGMENT_LENGTH - Long.BYTES), buffer.getLong(boundary - Long.BYTES));
                assertEquals(longOf(2, 0), buffer.getLong(boundary));
                buffer.putLong(boundary - Integer.BYTES, 0x1122334455667788L);
                assertEquals(0x55667788, readInt(first.getChannel(), 2 * SEGMENT_LENGTH - Integer.BYTES));
                assertEquals(0x11223344, readInt(second.getChannel(), 0));
            } finally {
                ContiguousMappings.unmap(address, SEGMENT_LENGTH, 2);
            }
        }
    }

    @Test
    void mapsOneFileRangeSeveralTimesAsMirror() throws IOException {
        assumeSupported();
        try (final RandomAccessFile file = file("mirror", SEGMENT_LENGTH, 3)) {
            final FileChannel channel = file.getChannel();
            final FileChannel[] channels = {channel, channel, channel};
            final long address = ContiguousMappings.map(channels, new long[3], 3, SEGMENT_LENGTH, MapMode.READ_WRITE,
                    GRANULARITY);
            try {
                final MemoryBufferFlyweight buffer = buffer(address, 3 * SEGMENT_LENGTH);
                final int end = (int) SEGMENT_LENGTH;
                buffer.putLong(end - Integer.BYTES, 0x1122334455667788L);
                assertEquals(0x55667788, buffer.getInt(2 * end - Integer.BYTES));
                assertEquals(0x11223344, buffer.getInt(0));
                assertEquals(0x11223344, buffer.getInt(2 * end));
                assertEquals(0x11223344, readInt(channel, 0));
            } finally {
                ContiguousMappings.unmap(address, SEGMENT_LENGTH, 3);
            }
        }
    }

    @Test
    void mapsReadOnly() throws IOException {
        assumeSupported();
        try (final RandomAccessFile file = file("readOnly", SEGMENT_LENGTH, 4)) {
            final FileChannel channel = file.getChannel();
            final long address = ContiguousMappings.map(new FileChannel[]{channel, channel}, new long[2], 2,
                    SEGMENT_LENGTH, MapMode.READ_ONLY, GRANULARITY);
            try {
                final MemoryBufferFlyweight buffer = buffer(address, 2 * SEGMENT_LENGTH);
                buffer.makeReadOnly();
                assertEquals(longOf(4, 0), buffer.getLong(0));
                assertEquals(longOf(4, 0), buffer.getLong((int) SEGMENT_LENGTH));
            } finally {
                ContiguousMappings.unmap(address, SEGMENT_LENGTH, 2);
            }
        }
    }

    @Test
    void alignsMappingToAlignment() throws IOException {
        assumeSupported();
        assumeTrue(!OS.WINDOWS, "alignment beyond the granularity is not supported on Windows");
        try (final RandomAccessFile file = file("aligned", HUGE_PAGE_SIZE, 5)) {
            final FileChannel channel = file.getChannel();
            final long address = ContiguousMappings.map(new FileChannel[]{channel, channel}, new long[2], 2,
                    HUGE_PAGE_SIZE, MapMode.READ_WRITE, HUGE_PAGE_SIZE);
            try {
                assertEquals(0, address & (HUGE_PAGE_SIZE - 1), "address=" + address);
                final MemoryBufferFlyweight buffer = buffer(address, 2 * HUGE_PAGE_SIZE);
                assertEquals(longOf(5, 0), buffer.getLong((int) HUGE_PAGE_SIZE));
            } finally {
                ContiguousMappings.unmap(address, HUGE_PAGE_SIZE, 2);
            }
        }
    }

    @Test
    void mapsAnonymousMemoryZeroFilledAsMirror() {
        assumeSupported();
        final long address = ContiguousMappings.mapAnonymous(SEGMENT_LENGTH, 3, GRANULARITY);
        try {
            assertMirror(address, SEGMENT_LENGTH, 3);
        } finally {
            ContiguousMappings.unmap(address, SEGMENT_LENGTH, 3);
        }
    }

    @Test
    void mapsAnonymousHugePagesOrFailsLeavingNothingMapped() {
        assumeSupported();
        assumeTrue(OS.LINUX);
        final long bytes = FileMappings.mappedBytes();
        final long count = FileMappings.mappingCount();
        final long address;
        try {
            address = ContiguousMappings.mapAnonymous(HUGE_PAGE_SIZE, 2, HUGE_PAGE_SIZE);
        } catch (final UncheckedIOException e) {
            //no huge pages reserved, as on CI
            assertEquals(bytes, FileMappings.mappedBytes());
            assertEquals(count, FileMappings.mappingCount());
            return;
        }
        try {
            assertEquals(0, address & (HUGE_PAGE_SIZE - 1), "address=" + address);
            assertMirror(address, HUGE_PAGE_SIZE, 2);
        } finally {
            ContiguousMappings.unmap(address, HUGE_PAGE_SIZE, 2);
        }
    }

    @Test
    void countsMappedBytesAndOneMappingPerContiguousMapping() {
        assumeSupported();
        final long bytes = FileMappings.mappedBytes();
        final long count = FileMappings.mappingCount();
        final long address = ContiguousMappings.mapAnonymous(SEGMENT_LENGTH, 2, GRANULARITY);
        assertEquals(bytes + 2 * SEGMENT_LENGTH, FileMappings.mappedBytes());
        assertEquals(count + 1, FileMappings.mappingCount());
        ContiguousMappings.unmap(address, SEGMENT_LENGTH, 2);
        assertEquals(bytes, FileMappings.mappedBytes());
        assertEquals(count, FileMappings.mappingCount());
    }

    @Test
    void rejectsInvalidArguments() throws IOException {
        assumeSupported();
        try (final RandomAccessFile file = file("invalid", SEGMENT_LENGTH, 6)) {
            final FileChannel[] channels = {file.getChannel(), file.getChannel()};
            final long[] positions = new long[2];
            assertInvalid(() -> ContiguousMappings.map(channels, positions, 0, SEGMENT_LENGTH, MapMode.READ_WRITE,
                    GRANULARITY));
            assertInvalid(() -> ContiguousMappings.map(channels, positions, 3, SEGMENT_LENGTH, MapMode.READ_WRITE,
                    GRANULARITY));
            assertInvalid(() -> ContiguousMappings.map(channels, positions, 2, SEGMENT_LENGTH - 1,
                    MapMode.READ_WRITE, GRANULARITY));
            assertInvalid(() -> ContiguousMappings.map(channels, new long[]{0, GRANULARITY / 2}, 2, SEGMENT_LENGTH,
                    MapMode.READ_WRITE, GRANULARITY));
            assertInvalid(() -> ContiguousMappings.map(channels, new long[]{0, -SEGMENT_LENGTH}, 2, SEGMENT_LENGTH,
                    MapMode.READ_WRITE, GRANULARITY));
            assertInvalid(() -> ContiguousMappings.map(channels, positions, 2, SEGMENT_LENGTH, MapMode.PRIVATE,
                    GRANULARITY));
            assertInvalid(() -> ContiguousMappings.map(channels, positions, 2, SEGMENT_LENGTH, MapMode.READ_WRITE,
                    3L * GRANULARITY));
            assertInvalid(() -> ContiguousMappings.map(channels, positions, 2, SEGMENT_LENGTH, MapMode.READ_WRITE,
                    GRANULARITY / 2));
            assertInvalid(() -> ContiguousMappings.mapAnonymous(SEGMENT_LENGTH, 0, GRANULARITY));
            assertInvalid(() -> ContiguousMappings.mapAnonymous(SEGMENT_LENGTH, 2, 4 * SEGMENT_LENGTH));
        }
    }

    private static void assumeSupported() {
        assumeTrue(EXPECTED_SUPPORT == ContiguousMappingSupport.SUPPORTED, EXPECTED_SUPPORT::description);
    }

    private static void assertInvalid(final Runnable mapping) {
        assertThrows(IllegalArgumentException.class, mapping::run);
    }

    private static void assertMirror(final long address, final long segmentLength, final int copies) {
        final MemoryBufferFlyweight buffer = buffer(address, copies * segmentLength);
        final int length = (int) segmentLength;
        for (int copy = 0; copy < copies; copy++) {
            assertEquals(0, buffer.getLong(copy * length), "copy=" + copy);
        }
        buffer.putLong(length - Integer.BYTES, 0x1122334455667788L);
        for (int copy = 0; copy < copies; copy++) {
            assertEquals(0x11223344, buffer.getInt(copy * length), "copy=" + copy);
            assertEquals(0x55667788, buffer.getInt((copy + 1) * length - Integer.BYTES), "copy=" + copy);
        }
    }

    /** A file whose longs at each 8-byte position hold {@link #longOf(int, long)} */
    private RandomAccessFile file(final String name, final long length, final int tag) throws IOException {
        final RandomAccessFile file = new RandomAccessFile(tempDir.resolve(name + ".map").toFile(), "rw");
        final ByteBuffer data = ByteBuffer.allocate((int) length).order(ByteOrder.LITTLE_ENDIAN);
        for (long position = 0; position < length; position += Long.BYTES) {
            data.putLong(longOf(tag, position));
        }
        data.flip();
        while (data.hasRemaining()) {
            file.getChannel().write(data, data.position());
        }
        return file;
    }

    private static long longOf(final int tag, final long position) {
        return ((long) tag << 56) | position;
    }

    private static MemoryBufferFlyweight buffer(final long address, final long length) {
        final MemoryBufferFlyweight buffer = MemoryBuffers.flyweight();
        buffer.wrap(address, (int) length);
        return buffer;
    }

    private static int readInt(final FileChannel channel, final long position) throws IOException {
        final ByteBuffer data = ByteBuffer.allocate(Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        channel.read(data, position);
        return data.getInt(0);
    }
}
