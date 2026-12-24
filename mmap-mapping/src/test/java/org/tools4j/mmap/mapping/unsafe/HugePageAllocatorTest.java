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
package org.tools4j.mmap.mapping.unsafe;

import org.junit.jupiter.api.Test;
import org.tools4j.mmap.core.base.Describable;
import org.tools4j.mmap.core.base.ErrorListener;
import org.tools4j.mmap.core.internal.OS;
import org.tools4j.mmap.core.internal.TransparentHugePages;
import org.tools4j.mmap.mapping.api.FileInitialiser;
import org.tools4j.mmap.mapping.config.HugePageAdvice;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Unit test for {@link HugePageAllocator}, on Linux with Java 22 or later in {@code /dev/shm}, which is tmpfs,
 * allocating only if mounted with {@code huge=advise}.
 */
class HugePageAllocatorTest {

    private static final Describable OWNER = sb -> sb.append("HugePageAllocatorTest");
    private static final Path SHM = Paths.get("/dev/shm");

    @Test
    void allocatesSpaceOfZeroFilledFilesOnTmpfs() throws IOException {
        final long hugePageSize = TransparentHugePages.size();
        assumeTrue(OS.LINUX && Runtime.version().feature() >= 22 && hugePageSize > 0 && Files.isWritable(SHM),
                "needs Linux with transparent huge pages, Java 22 and /dev/shm");
        final Path dir = Files.createTempDirectory(SHM, "huge-page-allocator");
        final File file = dir.resolve("allocated.map").toFile();
        try (final RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
            final HugePageAdvisor advisor = HugePageAdvisor.forFile(OWNER, file, HugePageAdvice.HUGEPAGE,
                    ErrorListener.NO_OP);
            final HugePageAllocator allocator = new HugePageAllocator(file, FileInitialiser.ZERO, advisor);
            if (!TransparentHugePages.adviceOnly(file)) {
                assertFalse(advisor.hugeOnAdviceOnlyTmpfs());
                assertFalse(allocator.allocate(raf, 0, 2 * hugePageSize), "left to fallocate without huge=advise");
                assertEquals(0, raf.length());
                return;
            }
            assertTrue(advisor.hugeOnAdviceOnlyTmpfs());
            assertFalse(new HugePageAllocator(file, FileInitialiser.LAZY, advisor).allocate(raf, 0, hugePageSize),
                    "not zero filled");
            assertFalse(allocator.allocate(raf, 0, 4096), "smaller than a huge page");
            assertEquals(0, raf.length());
            final long size = 2 * hugePageSize + 65536;
            assertTrue(allocator.allocate(raf, 0, size));
            assertEquals(size, raf.length());
            assertTrue(allocator.allocate(raf, size, 2 * size));
            assertEquals(2 * size, raf.length());
            assertFalse(allocator.allocate(raf, 2 * size, size), "never truncates");
            assertEquals(2 * size, raf.length());
        } finally {
            Files.deleteIfExists(file.toPath());
            Files.delete(dir);
        }
    }

    @Test
    void allocatesNothingWithoutHugePageAdvice() throws IOException {
        final File file = new File("not-allocated.map");
        final HugePageAllocator allocator = new HugePageAllocator(file, FileInitialiser.ZERO, HugePageAdvisor.NONE);
        assertFalse(allocator.allocate(null, 0, 1L << 30));
    }
}
