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
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.queue.api.Appender;
import org.tools4j.mmap.queue.api.Index;
import org.tools4j.mmap.queue.api.Queue;
import org.tools4j.mmap.queue.api.QueueAdmin;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.SyncMode;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit test for {@link QueueSyncFile}.
 */
class QueueSyncFileTest {

    @TempDir
    Path tempDir;

    @Test
    void createdZeroFilledWithQueueSyncingOnly() throws IOException {
        create(dir("on"), OpenMode.CREATE, SyncMode.ON);
        assertZeroFilled(syncFile("on"));
        create(dir("off"), OpenMode.CREATE, SyncMode.OFF);
        assertFalse(syncFile("off").exists());
    }

    @Test
    void recreateReplacesOrDeletesSyncFile() throws IOException {
        final File dir = dir("queue");
        create(dir, OpenMode.CREATE, SyncMode.ON);
        writeJunk(syncFile("queue"));
        create(dir, OpenMode.RECREATE, SyncMode.ON);
        assertZeroFilled(syncFile("queue"));
        create(dir, OpenMode.RECREATE, SyncMode.OFF);
        assertFalse(syncFile("queue").exists());
    }

    @Test
    void copyAndCompactionCreateFreshSyncFile() throws IOException {
        final File dir = dir("queue");
        create(dir, OpenMode.CREATE, SyncMode.ON);
        writeJunk(syncFile("queue"));
        final QueueAdmin admin = QueueAdmin.of(dir);
        assertEquals(1, admin.copyTo(dir("copy")));
        assertZeroFilled(syncFile("copy"));
        assertEquals(1, admin.compact());
        assertZeroFilled(syncFile("queue"));
    }

    @Test
    void openedFileRaisesIndicesAndSetsFailedFlag() throws IOException {
        create(dir("queue"), OpenMode.CREATE, SyncMode.ON);
        try (final QueueSyncFile syncFile = QueueSyncFile.open(syncFile("queue"), AccessMode.READ_WRITE);
             final QueueSyncFile reader = QueueSyncFile.open(syncFile("queue"), AccessMode.READ_ONLY)) {
            assertEquals(Index.NULL, reader.persistedIndex());
            assertEquals(Index.NULL, reader.visibleIndex());
            syncFile.persist(5);
            syncFile.persist(3);
            assertEquals(5, reader.persistedIndex(), "only raised");
            assertEquals(Index.NULL, reader.visibleIndex(), "visible once published");
            syncFile.publish(5);
            syncFile.publish(3);
            assertEquals(5, reader.visibleIndex(), "only raised");
            syncFile.sync();
            assertFalse(reader.failed());
            syncFile.markFailed();
            syncFile.markFailed();
            assertTrue(reader.failed());
        }
        final ByteBuffer expected = ByteBuffer.allocate(QueueSyncFile.LENGTH).order(ByteOrder.LITTLE_ENDIAN);
        expected.putLong(0, 6).putLong(8, 2).putInt(40, 1).putLong(64, 6);
        assertArrayEquals(expected.array(), Files.readAllBytes(syncFile("queue").toPath()), "file format");
    }

    @Test
    void fileOpenedReadOnlyRejectsWrites() {
        create(dir("queue"), OpenMode.CREATE, SyncMode.ON);
        try (final QueueSyncFile syncFile = QueueSyncFile.open(syncFile("queue"), AccessMode.READ_ONLY)) {
            assertThrows(IllegalStateException.class, () -> syncFile.persist(0));
            assertThrows(IllegalStateException.class, () -> syncFile.publish(0));
            assertThrows(IllegalStateException.class, syncFile::markFailed);
            assertThrows(IllegalStateException.class, syncFile::sync);
        }
    }

    @Test
    void openRejectsMissingFileAndInvalidLength() throws IOException {
        assertThrows(IllegalStateException.class, () -> QueueSyncFile.open(syncFile("missing"), AccessMode.READ_ONLY));
        create(dir("queue"), OpenMode.CREATE, SyncMode.ON);
        Files.write(syncFile("queue").toPath(), new byte[QueueSyncFile.LENGTH - 8]);
        assertThrows(IllegalStateException.class, () -> QueueSyncFile.open(syncFile("queue"), AccessMode.READ_WRITE));
    }

    private File dir(final String name) {
        return tempDir.resolve(name).toFile();
    }

    private File syncFile(final String name) {
        return new QueueFiles(dir(name)).syncFile();
    }

    private static void create(final File dir, final OpenMode openMode, final SyncMode syncMode) {
        try (final Queue queue = Queue.open(dir, openMode, QueueConfig.configure().syncMode(syncMode));
             final Appender appender = queue.createAppender()) {
            appender.append(new byte[8]);
        }
    }

    private static void writeJunk(final File file) throws IOException {
        final byte[] junk = new byte[QueueSyncFile.LENGTH];
        Arrays.fill(junk, (byte) 0x5a);
        Files.write(file.toPath(), junk);
    }

    private static void assertZeroFilled(final File file) throws IOException {
        assertArrayEquals(new byte[QueueSyncFile.LENGTH], Files.readAllBytes(file.toPath()), file.getName());
    }
}
