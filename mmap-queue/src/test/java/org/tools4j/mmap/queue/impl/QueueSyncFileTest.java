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
import org.tools4j.mmap.core.base.ErrorListener;
import org.tools4j.mmap.core.base.LifecycleListener;
import org.tools4j.mmap.core.internal.BootIds;
import org.tools4j.mmap.core.internal.FileChannels;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.queue.admin.QueueAdmin;
import org.tools4j.mmap.queue.api.Appender;
import org.tools4j.mmap.queue.api.Index;
import org.tools4j.mmap.queue.api.Queue;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.SyncMode;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.UUID;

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
    void createdZeroFilledButForFileIdWithQueueSyncingOnly() throws IOException {
        create(dir("on"), OpenMode.CREATE, SyncMode.ON);
        assertFresh(syncFile("on"));
        create(dir("off"), OpenMode.CREATE, SyncMode.OFF);
        assertFalse(syncFile("off").exists());
    }

    @Test
    void recreateReplacesOrDeletesSyncFile() throws IOException {
        final File dir = dir("queue");
        create(dir, OpenMode.CREATE, SyncMode.ON);
        writeJunk(syncFile("queue"));
        create(dir, OpenMode.RECREATE, SyncMode.ON);
        assertFresh(syncFile("queue"));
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
        assertFresh(syncFile("copy"));
        assertEquals(1, admin.compact());
        assertFresh(syncFile("queue"));
    }

    @Test
    void openedFileRaisesIndicesAndSetsFailedFlag() throws IOException {
        createWithoutEntries(dir("queue"));
        try (final QueueSyncFile syncFile = open("queue", AccessMode.READ_WRITE);
             final QueueSyncFile reader = open("queue", AccessMode.READ_ONLY)) {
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
        expected.putLong(0, 6).putLong(8, 2).putLong(16, 1).putLong(24, 1).putLong(32, fileId(syncFile("queue")))
                .putInt(40, 1).putLong(64, 6);
        putBootId(expected);
        assertArrayEquals(expected.array(), Files.readAllBytes(syncFile("queue").toPath()), "file format");
    }

    @Test
    void fileIsCleanAfterWriterClosedUntilNewTerm() throws IOException {
        createWithoutEntries(dir("queue"));
        final long fileId = fileId(syncFile("queue"));
        try (final QueueSyncFile syncFile = open("queue", AccessMode.READ_WRITE);
             final QueueSyncFile reader = open("queue", AccessMode.READ_ONLY)) {
            assertEquals(1, reader.term(), "term of the creator");
            assertEquals(1, reader.closedTerm(), "closed by the creator");
            assertEquals(fileId, reader.fileId());
            assertEquals(fileId, reader.idOfFile());
            assertTrue(reader.clean(fileId), "created");
            assertFalse(reader.clean(fileId + 1), "copy");

            assertEquals(2, syncFile.startTerm(fileId + 1));
            assertEquals(2, reader.term());
            assertEquals(fileId + 1, reader.fileId());
            assertFalse(reader.clean(fileId + 1), "open term");
            syncFile.closeTerm(2);
            assertEquals(2, reader.closedTerm());
            assertTrue(reader.clean(fileId + 1), "closed term");
            assertFalse(reader.clean(fileId), "other file");

            assertEquals(3, syncFile.startTerm(fileId));
            assertFalse(reader.clean(fileId), "crashed term");
            syncFile.sync();
        }
        final ByteBuffer expected = ByteBuffer.allocate(QueueSyncFile.LENGTH).order(ByteOrder.LITTLE_ENDIAN);
        expected.putLong(16, 3).putLong(24, 2).putLong(32, fileId);
        putBootId(expected);
        assertArrayEquals(expected.array(), Files.readAllBytes(syncFile("queue").toPath()), "file format");
    }

    @Test
    void fileOpenedReadOnlyRejectsWrites() {
        createWithoutEntries(dir("queue"));
        try (final QueueSyncFile syncFile = open("queue", AccessMode.READ_ONLY)) {
            assertThrows(IllegalStateException.class, () -> syncFile.persist(0));
            assertThrows(IllegalStateException.class, () -> syncFile.publish(0));
            assertThrows(IllegalStateException.class, syncFile::markFailed);
            assertThrows(IllegalStateException.class, () -> syncFile.startTerm(1));
            assertThrows(IllegalStateException.class, () -> syncFile.closeTerm(1));
            assertThrows(IllegalStateException.class, syncFile::sync);
        }
    }

    @Test
    void openRejectsMissingFileAndInvalidLength() throws IOException {
        assertThrows(IllegalStateException.class, () -> open("missing", AccessMode.READ_ONLY));
        createWithoutEntries(dir("queue"));
        Files.write(syncFile("queue").toPath(), new byte[QueueSyncFile.LENGTH - 8]);
        assertThrows(IllegalStateException.class, () -> open("queue", AccessMode.READ_WRITE));
    }

    private QueueSyncFile open(final String name, final AccessMode accessMode) {
        return QueueSyncFile.open(syncFile(name), accessMode, LifecycleListener.NO_OP, ErrorListener.NO_OP);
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

    /** Creates a queue that syncs, without entries, so that its durable index stays unset */
    private static void createWithoutEntries(final File dir) {
        Queue.open(dir, OpenMode.CREATE, QueueConfig.configure().syncMode(SyncMode.ON)).close();
    }

    private static void writeJunk(final File file) throws IOException {
        final byte[] junk = new byte[QueueSyncFile.LENGTH];
        Arrays.fill(junk, (byte) 0x5a);
        Files.write(file.toPath(), junk);
    }

    private static long fileId(final File file) throws IOException {
        try (final FileChannel channel = FileChannel.open(file.toPath())) {
            return FileChannels.fileId(channel);
        }
    }

    /**
     * Asserts that the sync file was created zero-filled but for its file ID, and then raised by one sync of the
     * queue's single entry when it closed: persisted and visible durable index 0, stored as 1, and sync counter 1, and
     * term 1, closed cleanly
     */
    private static void assertFresh(final File file) throws IOException {
        final ByteBuffer expected = ByteBuffer.allocate(QueueSyncFile.LENGTH).order(ByteOrder.LITTLE_ENDIAN);
        expected.putLong(0, 1).putLong(8, 1).putLong(16, 1).putLong(24, 1).putLong(32, fileId(file))
                .putLong(64, 1);
        putBootId(expected);
        assertArrayEquals(expected.array(), Files.readAllBytes(file.toPath()), file.getName());
    }

    /** Puts the boot ID of this host, written with the term */
    private static void putBootId(final ByteBuffer expected) {
        final UUID bootId = BootIds.current();
        if (bootId != null) {
            expected.putLong(48, bootId.getMostSignificantBits()).putLong(56, bootId.getLeastSignificantBits());
        }
    }
}
