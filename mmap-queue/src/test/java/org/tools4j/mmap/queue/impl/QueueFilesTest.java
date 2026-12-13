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
package org.tools4j.mmap.queue.impl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit test for {@link QueueFiles}.
 */
class QueueFilesTest {

    @TempDir
    Path tempDir;

    @Test
    void deleteAllButMetaAndLockFilesKeepsMetaFileLockFilesAndNonQueueFiles() throws IOException {
        final File dir = tempDir.resolve("queue").toFile();
        assertTrue(dir.mkdir());
        final QueueFiles files = new QueueFiles(dir);
        final File other = new File(dir, "other.txt");
        for (final File file : new File[] {files.metaFile(), files.openLockFile(), files.headerFile(),
                files.idPoolFile(), files.payloadFile(0), files.payloadFile(7), other}) {
            assertTrue(file.createNewFile(), file.toString());
        }

        files.deleteAllButMetaAndLockFiles();

        assertEquals(Set.of(files.metaFile().getName(), files.openLockFile().getName(), other.getName()),
                names(dir.listFiles()));
    }

    @Test
    void isLockFileByNameOnly() {
        final QueueFiles files = new QueueFiles(tempDir.resolve("queue").toFile());
        final QueueFiles copy = new QueueFiles(tempDir.resolve("queue.compacting").toFile());
        assertTrue(QueueFiles.isLockFile(files.openLockFile()));
        assertTrue(QueueFiles.isLockFile(copy.openLockFile()));
        assertTrue(QueueFiles.isLockFile(new File(tempDir.toFile(), copy.openLockFile().getName())));
        for (final File file : new File[] {files.metaFile(), files.headerFile(), files.idPoolFile(),
                files.syncFile(), files.payloadFile(0)}) {
            assertFalse(QueueFiles.isLockFile(file), file.toString());
        }
    }

    private static Set<String> names(final File[] files) {
        return Arrays.stream(files).map(File::getName).collect(Collectors.toSet());
    }
}
