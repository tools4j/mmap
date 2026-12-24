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
import org.junit.jupiter.api.io.TempDir;
import org.tools4j.mmap.core.base.Describable;
import org.tools4j.mmap.core.base.ErrorListener;
import org.tools4j.mmap.core.internal.FileChannels;
import org.tools4j.mmap.core.internal.OS;
import org.tools4j.mmap.core.internal.PageAdviceResult;
import org.tools4j.mmap.core.internal.TransparentHugePages;
import org.tools4j.mmap.mapping.config.HugePageAdvice;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel.MapMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit test for {@link HugePageAdvisor}.
 */
class HugePageAdvisorTest {

    private static final Describable OWNER = sb -> sb.append("HugePageAdvisorTest");
    /** The advice result in this JVM: tests run with native access enabled, CI on Linux with transparent huge pages */
    private static final boolean ADVISED = Runtime.version().feature() >= 22 && OS.LINUX &&
            TransparentHugePages.size() > 0;
    private static final int LENGTH = 4 * 1024 * 1024;

    @TempDir
    Path tempDir;

    @Test
    void offAndAutoOutsideTmpfsGiveNoAdvice() {
        final File file = tempDir.resolve("advised.map").toFile();
        assertSame(HugePageAdvisor.NONE, HugePageAdvisor.forFile(OWNER, file, HugePageAdvice.OFF,
                ErrorListener.NO_OP));
        if (!tempDirOnTmpfs()) {
            assertSame(HugePageAdvisor.NONE, HugePageAdvisor.forFile(OWNER, file, HugePageAdvice.AUTO,
                    ErrorListener.NO_OP));
        }
        assertFalse(HugePageAdvisor.NONE.hugeOnAdviceOnlyTmpfs());
        assertEquals(123, HugePageAdvisor.NONE.advise(0, 0, 123), "nothing advised");
    }

    @Test
    void explicitAdviceIsGivenToMappingsOfWholeHugePages() throws IOException {
        final File file = tempDir.resolve("advised.map").toFile();
        final List<String> warnings = new ArrayList<>();
        final HugePageAdvisor advisor = HugePageAdvisor.forFile(OWNER, file, HugePageAdvice.HUGEPAGE,
                warningCollector(warnings));
        assertNotSame(HugePageAdvisor.NONE, advisor);
        final long hugePageSize = advisor.hugePageSize();
        final int length = LENGTH + 64 * 1024;
        try (final RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
            raf.setLength(length);
            final long address = FileChannels.map(raf.getChannel(), MapMode.READ_WRITE, 0, length);
            try {
                final int touchLength = advisor.advise(0, address, length);
                if (ADVISED) {
                    assertEquals(length - length % hugePageSize, touchLength, "whole huge pages to touch");
                    assertEquals(List.of(), warnings);
                } else {
                    assertEquals(length, touchLength);
                    assertTrue(warnings.size() <= 1, "once per JVM: " + warnings);
                    warnings.forEach(warning -> assertTrue(warning.startsWith("Huge page advice HUGEPAGE is not " +
                            "given"), warning));
                }
                if (hugePageSize > 0) {
                    assertEquals(length, advisor.advise(4096, address, length), "not at a huge page");
                }
            } finally {
                FileChannels.unmap(address, length);
            }
        }
    }

    @Test
    void autoWarnsOnlyIfNativeAccessIsNotEnabledOrAdviceFailed() {
        for (final PageAdviceResult result : PageAdviceResult.values()) {
            assertEquals(result == PageAdviceResult.NATIVE_ACCESS_DISABLED || result == PageAdviceResult.FAILED,
                    HugePageAdvisor.warns(false, result), "AUTO, " + result);
            assertEquals(result != PageAdviceResult.ADVISED, HugePageAdvisor.warns(true, result),
                    "explicit, " + result);
        }
    }

    private boolean tempDirOnTmpfs() {
        try {
            return "tmpfs".equals(Files.getFileStore(tempDir).type());
        } catch (final IOException e) {
            throw new AssertionError(e);
        }
    }

    static ErrorListener warningCollector(final List<String> warnings) {
        return new ErrorListener() {
            @Override
            public void onError(final Describable source, final String message, final Throwable error) {
                throw new AssertionError(message, error);
            }

            @Override
            public void onWarning(final Describable source, final CharSequence message) {
                warnings.add(message.toString());
            }
        };
    }
}
