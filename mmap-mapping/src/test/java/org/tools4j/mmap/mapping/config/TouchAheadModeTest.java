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
package org.tools4j.mmap.mapping.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.tools4j.mmap.core.platform.OS;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Unit test for {@link TouchAheadMode} and {@link PreTouchMethod#populates()}.
 */
class TouchAheadModeTest {
    @TempDir
    Path tempDir;

    @Test
    void pagesArePopulatedOnLinuxWithJava22OrLater() {
        final boolean populates = OS.LINUX && Runtime.version().feature() >= 22;
        assertEquals(populates, PreTouchMethod.MADVISE.populates());
        assertEquals(populates, PreTouchMethod.AUTO.populates(), "native access enabled for tests");
        assertFalse(PreTouchMethod.TOUCH.populates());
    }

    @ParameterizedTest(name = "preTouch={0}")
    @EnumSource(PreTouchMethod.class)
    void autoTouchesRegionsInMemoryIfPopulatingAndAdaptivelyOtherwise(final PreTouchMethod preTouchMethod)
            throws IOException {
        final boolean inMemory = Set.of("tmpfs", "ramfs", "hugetlbfs").contains(Files.getFileStore(tempDir).type());
        final TouchAheadMode expected = inMemory && preTouchMethod.populates() ? TouchAheadMode.REGION
                : TouchAheadMode.ADAPTIVE;
        assertEquals(expected, TouchAheadMode.AUTO.resolve(tempDir.resolve("file.mmap").toFile(), preTouchMethod));
        assertEquals(expected, TouchAheadMode.AUTO.resolve(tempDir.resolve("missing/file.mmap").toFile(),
                preTouchMethod), "through the nearest existing ancestor");
        final File shm = new File("/dev/shm");
        if (OS.LINUX && shm.isDirectory()) {
            assertEquals(preTouchMethod.populates() ? TouchAheadMode.REGION : TouchAheadMode.ADAPTIVE,
                    TouchAheadMode.AUTO.resolve(new File(shm, "file.mmap"), preTouchMethod), "tmpfs");
        }
    }

    @Test
    void otherModesAreResolvedAsTheyAre() {
        for (final TouchAheadMode mode : new TouchAheadMode[] {TouchAheadMode.ADAPTIVE, TouchAheadMode.REGION,
                TouchAheadMode.OFF}) {
            assertEquals(mode, mode.resolve(null, PreTouchMethod.AUTO), "without reading the file system");
        }
    }
}
