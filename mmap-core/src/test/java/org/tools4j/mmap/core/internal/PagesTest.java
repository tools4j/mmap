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
package org.tools4j.mmap.core.internal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.tools4j.mmap.core.buffer.MemoryBufferFlyweight;
import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.core.unsafe.UnsafeAccess;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel.MapMode;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Unit test for {@link Pages}.
 */
class PagesTest {

    private static final int PAGE_SIZE = UnsafeAccess.pageSize();
    private static final int LENGTH = 4 * PAGE_SIZE;

    /** The result of populating in this JVM: tests run with native access enabled, CI on Linux 5.14 or later */
    private static final PageAdviceResult SUPPORTED = Runtime.version().feature() < 22 ?
            PageAdviceResult.JDK_UNSUPPORTED : OS.LINUX ? PageAdviceResult.ADVISED : PageAdviceResult.PLATFORM_UNSUPPORTED;

    @TempDir
    Path tempDir;

    @Test
    void populatesWritableAndReadOnlyMappingsLeavingTheirDataUnchanged() throws IOException {
        try (final RandomAccessFile file = new RandomAccessFile(tempDir.resolve("pages.map").toFile(), "rw")) {
            file.setLength(LENGTH);
            final long writable = FileChannels.map(file.getChannel(), MapMode.READ_WRITE, 0, LENGTH);
            try {
                final MemoryBufferFlyweight buffer = MemoryBuffers.flyweight();
                buffer.wrap(writable, LENGTH);
                for (int offset = 0; offset < LENGTH; offset += PAGE_SIZE) {
                    buffer.putLong(offset, offset + 1);
                }
                assertEquals(SUPPORTED, Pages.populate(writable, LENGTH, true, false));
                final long readOnly = FileChannels.map(file.getChannel(), MapMode.READ_ONLY, 0, LENGTH);
                try {
                    assertEquals(SUPPORTED, Pages.populate(readOnly, LENGTH, false, false));
                    buffer.wrap(readOnly, LENGTH);
                    buffer.makeReadOnly();
                    for (int offset = 0; offset < LENGTH; offset += PAGE_SIZE) {
                        assertEquals(offset + 1, buffer.getLong(offset), "offset=" + offset);
                    }
                } finally {
                    FileChannels.unmap(readOnly, LENGTH);
                }
            } finally {
                FileChannels.unmap(writable, LENGTH);
            }
        }
    }

    @Test
    void populatingBeyondTheEndOfTheFileFails() throws IOException {
        assumeTrue(OS.LINUX, "Windows cannot map a read-only file beyond its end, other platforms have no madvise");
        try (final RandomAccessFile file = new RandomAccessFile(tempDir.resolve("short.map").toFile(), "rw")) {
            file.setLength(PAGE_SIZE);
            final long address = FileChannels.map(file.getChannel(), MapMode.READ_ONLY, 0, LENGTH);
            try {
                final PageAdviceResult population = Pages.populate(address, LENGTH, false, false);
                assertEquals(SUPPORTED == PageAdviceResult.ADVISED ? PageAdviceResult.FAILED : SUPPORTED, population);
            } finally {
                FileChannels.unmap(address, LENGTH);
            }
            assertEquals(PAGE_SIZE, file.length(), "not extended");
        }
    }

    @Test
    void onlyFailureAndSuccessLeaveTouchingAlone() {
        for (final PageAdviceResult population : PageAdviceResult.values()) {
            assertEquals(population != PageAdviceResult.ADVISED && population != PageAdviceResult.FAILED,
                    population.unsupported(), population.toString());
            assertFalse(population.description().isEmpty(), population.toString());
        }
    }
}
