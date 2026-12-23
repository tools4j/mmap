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
import org.tools4j.mmap.core.internal.LockFile;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit test for {@link QueueFiles}.
 */
class QueueFilesTest {

    @TempDir
    Path tempDir;

    @Test
    void directoryWithoutNameOfItsOwnIsRejected() {
        for (final File dir : new File[] {File.listRoots()[0], new File("."), new File("././"), new File("a/..")}) {
            assertThrows(IllegalArgumentException.class, () -> new QueueFiles(dir), dir.getPath());
        }
    }

    @Test
    void filesAreNamedAfterTheDirectory() {
        final QueueFiles files = new QueueFiles(tempDir.resolve("orders").toFile());
        assertEquals("orders", files.queueName());
        assertEquals("orders_meta.mmq", files.metaFile().getName());
        assertEquals("orders_data_3.mmq", files.payloadFile(3).getName());
    }

    @Test
    void deleteAllButMetaFileKeepsMetaFileLockFilesAndNonQueueFiles() throws IOException {
        final File dir = tempDir.resolve("queue").toFile();
        assertTrue(dir.mkdir());
        final QueueFiles files = new QueueFiles(dir);
        final File other = new File(dir, "other.txt");
        final File headerLockFile = LockFile.fileFor(files.headerFile());
        for (final File file : new File[] {files.metaFile(), files.openLockFile(), files.headerFile(), headerLockFile,
                files.payloadFile(0), files.payloadFile(7), other}) {
            assertTrue(file.createNewFile(), file.toString());
        }

        files.deleteAllButMetaFile();

        assertEquals(Set.of(files.metaFile().getName(), files.openLockFile().getName(), headerLockFile.getName(),
                other.getName()), names(dir.listFiles()));
    }

    @Test
    void namesDataFilesAndLockFiles() {
        final QueueFiles files = new QueueFiles(tempDir.resolve("q").toFile());
        assertEquals("q_meta.mmq", files.metaFile().getName());
        assertEquals("q_head.mmq", files.headerFile().getName());
        assertEquals("q_head_0.mmq", files.firstHeaderFile(true).getName());
        assertEquals("q_data_7.mmq", files.payloadFile(7).getName());
        assertEquals("q_data_7_0.mmq", files.firstPayloadFile(7, true).getName());
        assertEquals("q_sync.mmq", files.syncFile().getName());
        assertEquals("q_open.lck", files.openLockFile().getName());
        assertEquals("q_writ.lck", files.writerLockFile().getName());
        assertEquals("q_read.lck", files.readerLockFile().getName());
        assertEquals("q_head.lck", LockFile.fileFor(files.headerFile()).getName());
        assertEquals("q_data_7.lck", LockFile.fileFor(files.payloadFile(7)).getName());
    }

    @Test
    void createLockFilesCreatesOpenWriterAndReaderLockFilesUnlessTheyExist() throws IOException {
        final File dir = tempDir.resolve("queue").toFile();
        assertTrue(dir.mkdir());
        final QueueFiles files = new QueueFiles(dir);
        assertTrue(files.writerLockFile().createNewFile());
        final Object writerLockFileKey = fileKey(files.writerLockFile());

        files.createLockFiles();
        files.createLockFiles();

        assertEquals(Set.of(files.openLockFile().getName(), files.writerLockFile().getName(),
                files.readerLockFile().getName()), names(dir.listFiles()));
        assertEquals(writerLockFileKey, fileKey(files.writerLockFile()), "existing file kept");
        assertEquals(0, files.readerLockFile().length());
    }

    @Test
    void listsDataFilesWithoutOrWithLockFiles() throws IOException {
        final File dir = tempDir.resolve("queue").toFile();
        assertTrue(dir.mkdir());
        final QueueFiles files = new QueueFiles(dir);
        for (final File file : new File[] {files.metaFile(), files.openLockFile(), files.headerFile(),
                new File(dir, "other.txt")}) {
            assertTrue(file.createNewFile(), file.toString());
        }
        assertEquals(Set.of(files.metaFile().getName(), files.headerFile().getName()), names(files.listFiles()));
        assertEquals(Set.of(files.metaFile().getName(), files.headerFile().getName(),
                files.openLockFile().getName()), names(QueueFiles.listFilesAndLockFiles(dir)));
        assertEquals(0, QueueFiles.listFiles(new File(dir, "missing")).length);
    }

    private static Set<String> names(final File[] files) {
        return Arrays.stream(files).map(File::getName).collect(Collectors.toSet());
    }

    private static Object fileKey(final File file) throws IOException {
        return Files.readAttributes(file.toPath(), BasicFileAttributes.class).fileKey();
    }
}
