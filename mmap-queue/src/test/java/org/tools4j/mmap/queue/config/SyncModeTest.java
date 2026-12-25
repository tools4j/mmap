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
package org.tools4j.mmap.queue.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.tools4j.mmap.core.internal.OS;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Unit test for {@link SyncMode}.
 */
class SyncModeTest {
    @TempDir
    Path tempDir;

    @Test
    void autoIsOffOnlyInMemory() throws IOException {
        final File dir = tempDir.toFile();
        final boolean inMemory = Set.of("tmpfs", "ramfs", "hugetlbfs").contains(Files.getFileStore(tempDir).type());
        assertEquals(inMemory ? SyncMode.OFF : SyncMode.ON, SyncMode.AUTO.resolve(dir));
        final File shm = new File("/dev/shm");
        if (OS.LINUX && shm.isDirectory()) {
            assertEquals(SyncMode.OFF, SyncMode.AUTO.resolve(shm), "tmpfs");
        }
    }

    @Test
    void onAndOffAreResolvedAsTheyAre() {
        final File missing = tempDir.resolve("missing").toFile();
        assertEquals(SyncMode.ON, SyncMode.ON.resolve(missing), "without reading the file system");
        assertEquals(SyncMode.OFF, SyncMode.OFF.resolve(missing));
    }

    @Test
    void autoFailsIfTheFileSystemCannotBeDetermined() {
        assertEquals(SyncMode.AUTO.resolve(tempDir.toFile()), SyncMode.AUTO.resolve(tempDir.resolve("queue").toFile()),
                "through the parent directory");
        assertThrows(UncheckedIOException.class,
                () -> SyncMode.AUTO.resolve(tempDir.resolve("missing").resolve("queue").toFile()));
    }
}
