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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.mapping.impl.RollingFiles;
import org.tools4j.mmap.queue.admin.QueueAdmin;
import org.tools4j.mmap.queue.api.Appender;
import org.tools4j.mmap.queue.api.Durability;
import org.tools4j.mmap.queue.api.Entry;
import org.tools4j.mmap.queue.api.EntryHeader;
import org.tools4j.mmap.queue.api.Index;
import org.tools4j.mmap.queue.api.IterableContext;
import org.tools4j.mmap.queue.api.Queue;
import org.tools4j.mmap.queue.api.SyncState;
import org.tools4j.mmap.queue.config.ChecksumMode;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.QueueLayoutConfig;
import org.tools4j.mmap.queue.config.SyncMode;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.tools4j.mmap.mapping.impl.Constants.REGION_SIZE_GRANULARITY;

/**
 * Unit test for {@link QueueAdmin} and {@link QueueAdminImpl}.
 */
class QueueAdminTest {
    private static final int REGION_SIZE = (int) REGION_SIZE_GRANULARITY;
    /** Enough entries of two appenders to span several header regions and rolled payload files */
    private static final int ENTRIES = 3 * REGION_SIZE / Long.BYTES;

    @TempDir
    Path tempDir;

    @ParameterizedTest(name = "rollPayloadFiles={0}")
    @ValueSource(booleans = {true, false})
    void enablingChecksumsChecksumsAllExistingEntries(final boolean rollPayloadFiles) {
        final File dir = queueDir();
        final List<String> expected = appendEntries(dir, config(ChecksumMode.OFF, rollPayloadFiles));
        final QueueAdmin admin = QueueAdmin.of(dir);
        assertEquals(ENTRIES, admin.enableChecksums());
        assertEquals(ChecksumMode.ON, admin.layout().checksumMode());
        assertEquals(0, admin.enableChecksums(), "on already");
        assertEquals(ENTRIES, admin.validateChecksums(index -> fail("invalid entry " + index)));
        try (final Queue queue = Queue.open(dir, OpenMode.READ_WRITE)) {
            assertEquals(ChecksumMode.ON, queue.layout().checksumMode());
            try (final Appender appender = queue.createAppender()) {
                expected.add("appended after enabling");
                appender.append("appended after enabling".getBytes(StandardCharsets.US_ASCII));
            }
            assertEquals(expected, readAll(queue, true));
        }
    }

    @Test
    void readersOfQueueOpenedBeforeKeepTheirChecksumMode() {
        final File dir = queueDir();
        Queue.open(dir, OpenMode.CREATE, config(ChecksumMode.OFF, true)).close();
        try (final Queue reader = Queue.open(dir, OpenMode.READ_ONLY)) {
            QueueAdmin.of(dir).enableChecksums();
            assertEquals(ChecksumMode.OFF, reader.layout().checksumMode(), "layout of the queue opened before");
            try (final Queue queue = Queue.open(dir, OpenMode.READ_WRITE);
                 final Appender appender = queue.createAppender()) {
                assertEquals(ChecksumMode.ON, queue.layout().checksumMode());
                appender.append("appended after enabling".getBytes(StandardCharsets.US_ASCII));
            }
        }
        try (final Queue queue = Queue.open(dir, OpenMode.READ_ONLY)) {
            assertEquals(List.of("appended after enabling"), readAll(queue, true));
        }
    }

    @Test
    void disablingChecksumsIgnoresStoredChecksums() {
        final File dir = queueDir();
        final List<String> expected = appendEntries(dir, config(ChecksumMode.ON, true));
        final QueueAdmin admin = QueueAdmin.of(dir);
        admin.disableChecksums();
        assertEquals(ChecksumMode.OFF, admin.layout().checksumMode());
        admin.disableChecksums();
        assertEquals(ChecksumMode.OFF, admin.layout().checksumMode(), "off already");
        try (final Queue queue = Queue.open(dir, OpenMode.READ_WRITE)) {
            assertEquals(ChecksumMode.OFF, queue.layout().checksumMode());
            try (final Appender appender = queue.createAppender()) {
                expected.add("appended after disabling");
                appender.append("appended after disabling".getBytes(StandardCharsets.US_ASCII));
            }
            assertEquals(expected, readAll(queue, false));
        }
    }

    @Test
    void checksumsCanBeEnabledAgainAfterDisabling() {
        final File dir = queueDir();
        final List<String> expected = appendEntries(dir, config(ChecksumMode.ON, true));
        final QueueAdmin admin = QueueAdmin.of(dir);
        admin.disableChecksums();
        try (final Queue queue = Queue.open(dir, OpenMode.READ_WRITE);
             final Appender appender = queue.createAppender()) {
            expected.add("appended without checksum");
            appender.append("appended without checksum".getBytes(StandardCharsets.US_ASCII));
        }
        assertEquals(ENTRIES + 1, admin.enableChecksums());
        try (final Queue queue = Queue.open(dir, OpenMode.READ_ONLY)) {
            assertEquals(expected, readAll(queue, true));
        }
    }

    @Test
    void enablingChecksumsOfQueueWithoutEntries() {
        final File dir = queueDir();
        Queue.open(dir, OpenMode.CREATE, config(ChecksumMode.OFF, true)).close();
        final QueueAdmin admin = QueueAdmin.of(dir);
        assertEquals(0, admin.enableChecksums());
        assertEquals(ChecksumMode.ON, admin.layout().checksumMode());
    }

    @Test
    void queueOpenForWritingPreventsChanges() {
        final File dir = queueDir();
        final QueueAdmin admin;
        try (final Queue ignored = Queue.open(dir, OpenMode.CREATE, config(ChecksumMode.OFF, true))) {
            admin = QueueAdmin.of(dir);
            final IllegalStateException exception = assertThrows(IllegalStateException.class,
                    admin::enableChecksums);
            assertEquals("Queue 'queue' is open for writing: close the queue instances opened for writing first",
                    exception.getMessage());
            assertEquals(ChecksumMode.OFF, admin.layout().checksumMode());
        }
        admin.enableChecksums();
        assertEquals(ChecksumMode.ON, admin.layout().checksumMode());
    }

    @Test
    void appenderIdsHeldWithoutWriterDoNotPreventChanges() {
        final File dir = queueDir();
        Queue.open(dir, OpenMode.CREATE, config(ChecksumMode.OFF, true)).close();
        try (final AppenderIdPool pool = new AppenderIdPool(new QueueFiles(dir).idPoolFile())) {
            //ID of a crashed appender, released by the next first writer
            assertEquals(0, pool.acquire());
            final QueueAdmin admin = QueueAdmin.of(dir);
            admin.enableChecksums();
            assertEquals(1, acquiredIds(dir), "left to the next first writer");
            assertArrayEquals(new int[]{0}, admin.releaseAllAppenderIds());
            assertArrayEquals(new int[0], admin.releaseAllAppenderIds(), "none held");
        }
    }

    @Test
    void releasesGivenAppenderIdsThatAreHeld() {
        final File dir = queueDir();
        Queue.open(dir, OpenMode.CREATE, config(ChecksumMode.OFF, true)).close();
        try (final AppenderIdPool pool = new AppenderIdPool(new QueueFiles(dir).idPoolFile())) {
            //IDs of crashed appenders
            for (int id = 0; id < 3; id++) {
                assertEquals(id, pool.acquire());
            }
            final QueueAdmin admin = QueueAdmin.of(dir);
            assertThrows(IllegalArgumentException.class, () -> admin.releaseAppenderIds(2, 256));
            assertThrows(IllegalArgumentException.class, () -> admin.releaseAppenderIds(-1));
            assertEquals(3, acquiredIds(dir), "none released for an invalid ID");
            assertArrayEquals(new int[]{2, 0}, admin.releaseAppenderIds(2, 5, 0));
            assertEquals(1, acquiredIds(dir));
        }
    }

    @Test
    void adminHoldsNoLocksBetweenOperations() {
        final File dir = queueDir();
        Queue.open(dir, OpenMode.CREATE, config(ChecksumMode.OFF, true)).close();
        final QueueAdmin admin = QueueAdmin.of(dir);
        admin.enableChecksums();
        try (final Queue queue = Queue.open(dir, OpenMode.READ_WRITE)) {
            queue.createAppender().close();
            assertEquals(ChecksumMode.ON, queue.layout().checksumMode());
        }
        admin.disableChecksums();
    }

    @Test
    void entryWithInvalidLengthIsRejected() throws IOException {
        final File dir = queueDir();
        appendEntries(dir, config(ChecksumMode.OFF, false));
        try (final RandomAccessFile payload = new RandomAccessFile(new QueueFiles(dir).payloadFile(0), "rw")) {
            payload.writeInt(-1);
        }
        final QueueAdmin admin = QueueAdmin.of(dir);
        final IllegalStateException exception = assertThrows(IllegalStateException.class,
                admin::enableChecksums);
        assertTrue(exception.getMessage().contains("of entry 0"), exception.getMessage());
        assertEquals(ChecksumMode.OFF, admin.layout().checksumMode(), "flag set only after all entries");
    }

    @Test
    void missingQueueIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> QueueAdmin.of(queueDir()));
    }

    @Test
    void validatingChecksumsReportsCorruptEntries() throws IOException {
        final File dir = queueDir();
        appendEntries(dir, config(ChecksumMode.ON, false));
        final QueueAdmin admin = QueueAdmin.of(dir);
        assertEquals(ENTRIES, admin.validateChecksums(index -> fail("invalid entry " + index)));
        //appender 0 appended the even entries: entry 0 at position 0, 7 bytes of data, entry 2 at position 16
        try (final RandomAccessFile payload = new RandomAccessFile(new QueueFiles(dir).payloadFile(0), "rw")) {
            payload.seek(EntryHeader.HEADER_LENGTH + 3);
            payload.write('X');
            payload.seek(16);
            payload.writeInt(-1);
        }
        final List<Long> invalid = new ArrayList<>();
        assertEquals(ENTRIES, admin.validateChecksums(invalid::add));
        assertEquals(List.of(0L, 2L), invalid);
    }

    @Test
    void validatingChecksumsWhileAppenderIsOpen() {
        final File dir = queueDir();
        try (final Queue queue = Queue.open(dir, OpenMode.CREATE, config(ChecksumMode.ON, true));
             final Appender appender = queue.createAppender()) {
            appender.append(new byte[8]);
            assertEquals(1, QueueAdmin.of(dir).validateChecksums(index -> fail("invalid entry " + index)));
            assertEquals(1, QueueAdmin.of(dir).size());
        }
    }

    @Test
    void validatingChecksumsRequiresChecksums() {
        final File dir = queueDir();
        appendEntries(dir, config(ChecksumMode.OFF, true));
        assertThrows(IllegalStateException.class, () -> QueueAdmin.of(dir).validateChecksums(index -> {}));
    }

    @Test
    void truncatingRemovesEntriesFromTheEnd() {
        final File dir = queueDir();
        final List<String> expected = appendEntries(dir, config(ChecksumMode.ON, true));
        final QueueAdmin admin = QueueAdmin.of(dir);
        assertEquals(10, admin.truncate(ENTRIES - 10));
        assertEquals(ENTRIES - 10, admin.size());
        assertEquals(0, admin.truncate(ENTRIES - 10), "truncated already");
        assertEquals(0, admin.truncate(ENTRIES), "beyond the end");
        final List<String> kept = new ArrayList<>(expected.subList(0, ENTRIES - 10));
        try (final Queue queue = Queue.open(dir, OpenMode.READ_WRITE)) {
            assertEquals(kept, readAll(queue, true));
            try (final Appender appender = queue.createAppender()) {
                kept.add("appended after truncating");
                assertEquals(ENTRIES - 10,
                        appender.append("appended after truncating".getBytes(StandardCharsets.US_ASCII)));
            }
            assertEquals(kept, readAll(queue, true));
        }
        assertEquals(ENTRIES - 9, admin.truncate(0));
        assertEquals(0, admin.size());
        assertThrows(IllegalArgumentException.class, () -> admin.truncate(-1));
    }

    @Test
    void truncatingRequiresExclusiveAccess() {
        final File dir = queueDir();
        appendEntries(dir, config(ChecksumMode.ON, false));
        try (final Queue queue = Queue.open(dir, OpenMode.READ_WRITE);
             final Appender ignored = queue.createAppender()) {
            assertThrows(IllegalStateException.class, () -> QueueAdmin.of(dir).truncate(0));
        }
        assertEquals(ENTRIES, QueueAdmin.of(dir).size());
    }

    @ParameterizedTest(name = "rollPayloadFiles={0}")
    @ValueSource(booleans = {true, false})
    void deletesUnusedFilesAfterTruncating(final boolean rollPayloadFiles) {
        final File dir = queueDir();
        final QueueConfig config = QueueConfig.configure(config(ChecksumMode.ON, rollPayloadFiles))
                .rollHeaderFile(true)
                .maxHeaderFileSize(REGION_SIZE)
                .toImmutableQueueConfig();
        final List<String> expected = appendEntries(dir, config);
        final QueueFiles files = new QueueFiles(dir);
        final QueueAdmin admin = QueueAdmin.of(dir);
        admin.deleteUnusedFiles();
        assertEquals(0, admin.deleteUnusedFiles().length, "none left");
        assertTrue(files.firstPayloadFile(1, rollPayloadFiles).exists());
        assertEquals(3, RollingFiles.listFiles(files.headerFile()).length, "header files");
        if (rollPayloadFiles) {
            assertTrue(RollingFiles.listFiles(files.payloadFile(0)).length > 1, "rolled payload files");
        }

        //keeps entry 0 of appender 0 only
        assertEquals(ENTRIES - 1, admin.truncate(1));
        final List<String> deleted = names(admin.deleteUnusedFiles());
        assertFalse(files.firstPayloadFile(1, rollPayloadFiles).exists(), "no entries of appender 1");
        assertTrue(deleted.contains(files.firstPayloadFile(1, rollPayloadFiles).getName()), deleted.toString());
        assertEquals(List.of(RollingFiles.fileForIndex(files.headerFile(), 0)),
                List.of(RollingFiles.listFiles(files.headerFile())));
        assertEquals(List.of(files.firstPayloadFile(0, rollPayloadFiles)),
                List.of(rollPayloadFiles ? RollingFiles.listFiles(files.payloadFile(0)) :
                        new File[]{files.payloadFile(0)}));
        assertEquals(0, admin.deleteUnusedFiles().length, "none left");

        try (final Queue queue = Queue.open(dir, OpenMode.READ_WRITE)) {
            final List<String> kept = new ArrayList<>(expected.subList(0, 1));
            try (final Appender appender0 = queue.createAppender();
                 final Appender appender1 = queue.createAppender()) {
                for (int i = 1; i < ENTRIES; i++) {
                    kept.add(expected.get(i));
                    assertEquals(i, (i % 2 == 0 ? appender0 : appender1)
                            .append(expected.get(i).getBytes(StandardCharsets.US_ASCII)));
                }
            }
            assertEquals(kept, readAll(queue, true));
        }
    }

    @ParameterizedTest(name = "rollPayloadFiles={0}")
    @ValueSource(booleans = {true, false})
    void compactionStoresEntriesWithOneAppender(final boolean rollPayloadFiles) {
        final File dir = queueDir();
        final List<String> expected = appendEntries(dir, config(ChecksumMode.ON, rollPayloadFiles));
        final QueueFiles files = new QueueFiles(dir);
        final QueueAdmin admin = QueueAdmin.of(dir);
        final QueueLayoutConfig layout = admin.layout();
        assertEquals(ENTRIES, admin.compact());
        assertEquals(layout, admin.layout());
        assertTrue(files.firstPayloadFile(0, rollPayloadFiles).exists());
        assertFalse(files.firstPayloadFile(1, rollPayloadFiles).exists(), "one appender");
        assertEquals(List.of("queue"), names(requireNonNull(dir.getParentFile().listFiles())));
        assertFalse(names(requireNonNull(dir.listFiles())).stream().anyMatch(name -> name.contains("compact")),
                "no copy left");
        assertTrue(files.writerLockFile().isFile(), "writer lock file kept");
        assertTrue(files.readerLockFile().isFile(), "reader lock file kept");
        assertEquals(0, acquiredIds(dir), "IDs released");
        assertEquals(ENTRIES, admin.validateChecksums(index -> fail("invalid entry " + index)));
        try (final Queue queue = Queue.open(dir, OpenMode.READ_WRITE)) {
            assertEquals(expected, readAll(queue, true));
            try (final Appender appender = queue.createAppender()) {
                expected.add("appended after compacting");
                assertEquals(ENTRIES, appender.append("appended after compacting".getBytes(StandardCharsets.US_ASCII)));
            }
            assertEquals(expected, readAll(queue, true));
        }
    }

    @Test
    void compactionWithOtherLayoutRemovesFilteredEntries() {
        final File dir = queueDir();
        final List<String> entries = appendEntries(dir, config(ChecksumMode.OFF, false));
        final List<Long> removed = new ArrayList<>();
        final QueueAdmin admin = QueueAdmin.of(dir);
        assertEquals(ENTRIES - 2, admin.compact(config(ChecksumMode.ON, true),
                entry -> entry.index() != 1 && entry.index() != 7, removed::add));
        assertEquals(List.of(1L, 7L), removed);
        assertEquals(ChecksumMode.ON, admin.layout().checksumMode());
        assertTrue(admin.layout().rollPayloadFiles());
        final List<String> expected = new ArrayList<>(entries);
        expected.remove(7);
        expected.remove(1);
        try (final Queue queue = Queue.open(dir, OpenMode.READ_ONLY)) {
            assertEquals(expected, readAll(queue, true));
        }
    }

    @Test
    void deletingEntriesMovesLaterEntriesDown() {
        final File dir = queueDir();
        final List<String> entries = appendEntries(dir, config(ChecksumMode.ON, false));
        final QueueAdmin admin = QueueAdmin.of(dir);
        assertThrows(IllegalArgumentException.class, () -> admin.deleteEntries(0, ENTRIES));
        assertThrows(IllegalArgumentException.class, () -> admin.deleteEntries(-1, 0));
        assertEquals(ENTRIES, admin.size(), "none removed");
        assertEquals(0, admin.deleteEntries());
        assertEquals(3, admin.deleteEntries(ENTRIES - 1, 5, 0, 5));
        final List<String> expected = new ArrayList<>(entries.subList(1, ENTRIES - 1));
        expected.remove(4);
        try (final Queue queue = Queue.open(dir, OpenMode.READ_ONLY)) {
            assertEquals(expected, readAll(queue, true));
        }
    }

    @Test
    void failedCompactionLeavesQueueUnchanged() throws IOException {
        final File dir = queueDir();
        appendEntries(dir, config(ChecksumMode.ON, false));
        try (final RandomAccessFile payload = new RandomAccessFile(new QueueFiles(dir).payloadFile(1), "rw")) {
            payload.seek(EntryHeader.HEADER_LENGTH + 3);
            payload.write('X');
        }
        final QueueAdmin admin = QueueAdmin.of(dir);
        final IllegalStateException exception = assertThrows(IllegalStateException.class, admin::compact);
        assertTrue(exception.getMessage().contains("Entry 1 "), exception.getMessage());
        assertFalse(compactionDir(dir, ".compacting").exists(), "copy deleted");
        assertEquals(0, acquiredIds(dir), "IDs released");
        final List<Long> invalid = new ArrayList<>();
        assertEquals(ENTRIES, admin.validateChecksums(invalid::add), "entries unchanged");
        assertEquals(List.of(1L), invalid);
    }

    @Test
    void compactionDiscardsCopyOfInterruptedCompactionBeforeCommit() throws IOException {
        final File dir = queueDir();
        final List<String> entries = appendEntries(dir, config(ChecksumMode.ON, false));
        final File copying = compactionDir(dir, ".compacting");
        assertTrue(copying.mkdir());
        Files.write(copying.toPath().resolve("queue.compacting_head.mmq"), new byte[16]);
        try (final Queue queue = Queue.open(dir, OpenMode.READ_ONLY)) {
            assertEquals(entries, readAll(queue, true), "queue unchanged");
        }
        assertEquals(ENTRIES, QueueAdmin.of(dir).compact());
        try (final Queue queue = Queue.open(dir, OpenMode.READ_ONLY)) {
            assertEquals(entries, readAll(queue, true));
        }
    }

    /** Steps of a compaction after its commit point, at which it is interrupted */
    enum Interruption { FLAG_SET, FILES_DELETED, FILES_PARTLY_MOVED, LAYOUT_WRITTEN }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Interruption.class)
    void interruptedCompactionIsCompletedByNextExclusiveOperation(final Interruption interruption) throws IOException {
        final File dir = queueDir();
        final List<String> entries = appendEntries(dir, config(ChecksumMode.OFF, true));
        final QueueAdmin admin = QueueAdmin.of(dir);
        final QueueLayoutConfig newLayout = config(ChecksumMode.ON, false);
        final File copying = compactionDir(dir, ".compacting");
        final File copied = compactionDir(dir, ".compacted");
        final QueueFiles files = new QueueFiles(dir);
        admin.copyTo(copying, true, newLayout, entry -> true, index -> {});
        try (final RandomAccessFile meta = new RandomAccessFile(files.metaFile(), "rw")) {
            QueueMetaFile.rewrite(meta.getChannel(), admin.layout(), true);
            if (interruption.compareTo(Interruption.FILES_DELETED) >= 0) {
                for (final File file : files.listFiles()) {
                    if (!file.equals(files.metaFile()) && !file.equals(files.idPoolFile())) {
                        Files.delete(file.toPath());
                    }
                }
                Files.move(copying.toPath(), copied.toPath());
            }
            if (interruption.compareTo(Interruption.FILES_PARTLY_MOVED) >= 0) {
                final File header = new File(copied, "queue.compacting_head_0.mmq");
                Files.move(header.toPath(), new File(dir, "queue_head_0.mmq").toPath());
            }
            if (interruption == Interruption.LAYOUT_WRITTEN) {
                for (final File file : QueueFiles.listFiles(copied)) {
                    if (file.getName().contains("_data_")) {
                        Files.move(file.toPath(), new File(dir, file.getName().replace("queue.compacting_",
                                "queue_")).toPath());
                    }
                }
                QueueMetaFile.rewrite(meta.getChannel(), QueueLayoutConfigImpl.of(newLayout, dir), true);
            }
        }
        final IllegalStateException exception = assertThrows(IllegalStateException.class,
                () -> Queue.open(dir, OpenMode.READ_ONLY));
        assertTrue(exception.getMessage().contains("is being compacted"), exception.getMessage());
        assertThrows(IllegalStateException.class, admin::size);

        assertEquals(0, admin.deleteUnusedFiles().length, "completes the compaction first");
        assertEquals(ChecksumMode.ON, admin.layout().checksumMode());
        assertFalse(admin.layout().rollPayloadFiles());
        assertFalse(copying.exists());
        assertFalse(copied.exists());
        try (final Queue queue = Queue.open(dir, OpenMode.READ_ONLY)) {
            assertEquals(entries, readAll(queue, true));
        }
    }

    private static File compactionDir(final File dir, final String suffix) {
        return new File(dir, dir.getName() + suffix);
    }

    @Test
    void keepsRolledPayloadFileWhoseOverlapHoldsTheLastEntry() {
        final File dir = queueDir();
        final QueueConfig config = config(ChecksumMode.ON, true);
        final int entryLength = 1000;
        final int entryBytes = EntryHeader.HEADER_LENGTH + entryLength;
        final long fileSize = config.maxPayloadFileSize();
        //the entry starting before the end of payload file 0 and ending in its overlap, beyond the max file size
        final int lastInFile0 = (int) (fileSize / entryBytes);
        assertTrue((long) lastInFile0 * entryBytes + entryBytes > fileSize, "entry reaches into the overlap");
        final List<String> expected = new ArrayList<>();
        try (final Queue queue = Queue.open(dir, OpenMode.CREATE, config);
             final Appender appender = queue.createAppender()) {
            for (int i = 0; i <= lastInFile0 + 2; i++) {
                expected.add(String.format("%04d", i).repeat(entryLength / 4));
                assertEquals(i, appender.append(expected.get(i).getBytes(StandardCharsets.US_ASCII)));
            }
        }
        final QueueFiles files = new QueueFiles(dir);
        final File file0 = RollingFiles.fileForIndex(files.payloadFile(0), 0);
        final File file1 = RollingFiles.fileForIndex(files.payloadFile(0), 1);
        assertTrue(file1.exists(), "entries after the overlap entry in payload file 1");

        final QueueAdmin admin = QueueAdmin.of(dir);
        assertEquals(2, admin.truncate(lastInFile0 + 1));
        final List<String> deleted = names(admin.deleteUnusedFiles());
        assertTrue(deleted.contains(file1.getName()), deleted.toString());
        assertEquals(List.of(file0), List.of(RollingFiles.listFiles(files.payloadFile(0))), "files created ahead too");

        final List<String> kept = new ArrayList<>(expected.subList(0, lastInFile0 + 1));
        try (final Queue queue = Queue.open(dir, OpenMode.READ_WRITE)) {
            assertEquals(kept, readAll(queue, true));
            try (final Appender appender = queue.createAppender()) {
                for (int i = lastInFile0 + 1; i < expected.size(); i++) {
                    kept.add(expected.get(i));
                    assertEquals(i, appender.append(expected.get(i).getBytes(StandardCharsets.US_ASCII)));
                }
            }
            assertEquals(kept, readAll(queue, true));
        }
        assertTrue(file1.exists(), "payload file 1 created again");
    }

    private static List<String> names(final File[] files) {
        final List<String> names = new ArrayList<>();
        for (final File file : files) {
            names.add(file.getName());
        }
        return names;
    }

    @ParameterizedTest(name = "rollPayloadFiles={0}")
    @ValueSource(booleans = {true, false})
    void copyKeepsEntriesIndicesAndLayout(final boolean rollPayloadFiles) {
        final File dir = queueDir();
        final List<String> expected = appendEntries(dir, config(ChecksumMode.ON, rollPayloadFiles));
        final File copyDir = copyDir();
        final QueueAdmin admin = QueueAdmin.of(dir);
        assertEquals(ENTRIES, admin.copyTo(copyDir));
        assertEquals(admin.layout(), QueueAdmin.of(copyDir).layout());
        try (final Queue copy = Queue.open(copyDir, OpenMode.READ_ONLY)) {
            assertEquals(expected, readAll(copy, true));
        }
        assertEquals(0, acquiredIds(dir), "IDs released");
    }

    @ParameterizedTest(name = "syncMode={0}")
    @EnumSource(value = SyncMode.class, names = {"ON", "OFF"})
    void copySyncsTheCopyThroughItsAppenderIfItSyncs(final SyncMode syncMode) {
        final File dir = queueDir();
        appendEntries(dir, QueueConfig.configure(config(ChecksumMode.ON, false)).syncMode(syncMode)
                .toImmutableQueueConfig());
        final File copyDir = copyDir();
        assertEquals(ENTRIES, QueueAdmin.of(dir).copyTo(copyDir));
        try (final Queue copy = Queue.open(copyDir, OpenMode.READ_ONLY)) {
            final Durability durability = copy.durability();
            if (syncMode == SyncMode.ON) {
                assertEquals(SyncState.OK, durability.syncState());
                assertEquals(ENTRIES - 1, durability.durableIndex(), "all entries durable");
            } else {
                assertEquals(SyncState.OFF, durability.syncState());
                assertEquals(Index.NULL, durability.durableIndex());
            }
        }
    }

    @Test
    void copyWithOtherLayoutRemovesFilteredEntries() {
        final File dir = queueDir();
        final List<String> entries = appendEntries(dir, config(ChecksumMode.OFF, false));
        final File copyDir = copyDir();
        final List<Long> removed = new ArrayList<>();
        final long copied = QueueAdmin.of(dir).copyTo(copyDir, true, config(ChecksumMode.ON, true),
                entry -> entry.index() % 5 != 0, removed::add);
        final List<String> expected = new ArrayList<>();
        final List<Long> expectedRemoved = new ArrayList<>();
        for (int i = 0; i < ENTRIES; i++) {
            if (i % 5 == 0) {
                expectedRemoved.add((long) i);
            } else {
                expected.add(entries.get(i));
            }
        }
        assertEquals(expected.size(), copied);
        assertEquals(expectedRemoved, removed);
        assertEquals(ChecksumMode.ON, QueueAdmin.of(copyDir).layout().checksumMode());
        assertEquals(copied, QueueAdmin.of(copyDir).validateChecksums(index -> fail("invalid entry " + index)));
        try (final Queue copy = Queue.open(copyDir, OpenMode.READ_ONLY)) {
            assertEquals(expected, readAll(copy, true));
        }
    }

    @Test
    void copyFailsForCorruptEntryUnlessRemoved() throws IOException {
        final File dir = queueDir();
        final List<String> entries = appendEntries(dir, config(ChecksumMode.ON, false));
        try (final RandomAccessFile payload = new RandomAccessFile(new QueueFiles(dir).payloadFile(0), "rw")) {
            payload.seek(EntryHeader.HEADER_LENGTH + 3);
            payload.write('X');
        }
        final File copyDir = copyDir();
        final QueueAdmin admin = QueueAdmin.of(dir);
        final IllegalStateException exception = assertThrows(IllegalStateException.class,
                () -> admin.copyTo(copyDir));
        assertTrue(exception.getMessage().contains("Entry 0 "), exception.getMessage());
        assertFalse(copyDir.exists(), "copy deleted");

        final List<Long> removed = new ArrayList<>();
        assertEquals(ENTRIES - 1, admin.copyTo(copyDir, true, admin.layout(),
                entry -> entry.storedChecksum() == entry.computeChecksum(), removed::add));
        assertEquals(List.of(0L), removed);
        try (final Queue copy = Queue.open(copyDir, OpenMode.READ_ONLY)) {
            assertEquals(entries.subList(1, ENTRIES), readAll(copy, true));
        }
    }

    @Test
    void copyFailsForEntryLongerThanMaxEntryLengthOfCopy() {
        final File dir = queueDir();
        //max entry length 2 * REGION_SIZE + 4096 - 8, versus REGION_SIZE + 4096 - 8 for the copy
        final QueueConfig largeRegions = QueueConfig.configure(config(ChecksumMode.ON, false))
                .payloadRegionSize(2 * REGION_SIZE)
                .toImmutableQueueConfig();
        try (final Queue queue = Queue.open(dir, OpenMode.CREATE, largeRegions);
             final Appender appender = queue.createAppender()) {
            appender.append(new byte[2 * REGION_SIZE]);
        }
        final File copyDir = copyDir();
        final IllegalStateException exception = assertThrows(IllegalStateException.class,
                () -> QueueAdmin.of(dir).copyTo(copyDir, true, config(ChecksumMode.ON, false), entry -> true,
                        index -> {}));
        assertTrue(exception.getMessage().contains("max entry length"), exception.getMessage());
        assertFalse(copyDir.exists(), "copy deleted");
    }

    @Test
    void copyToExistingQueueIsRejected() {
        final File dir = queueDir();
        appendEntries(dir, config(ChecksumMode.ON, false));
        final QueueAdmin admin = QueueAdmin.of(dir);
        assertThrows(IllegalArgumentException.class, () -> admin.copyTo(dir));
        assertEquals(ENTRIES, admin.copyTo(copyDir()));
        assertThrows(IllegalArgumentException.class, () -> admin.copyTo(copyDir()));
    }

    @Test
    void copyWithoutExclusiveAccessWhileAppenderIsOpen() {
        final File dir = queueDir();
        try (final Queue queue = Queue.open(dir, OpenMode.CREATE, config(ChecksumMode.ON, false));
             final Appender appender = queue.createAppender()) {
            appender.append(new byte[8]);
            appender.append(new byte[16]);
            final QueueAdmin admin = QueueAdmin.of(dir);
            assertThrows(IllegalStateException.class, () -> admin.copyTo(copyDir()));
            assertFalse(copyDir().exists(), "no copy");
            assertEquals(2, admin.copyTo(copyDir(), false));
        }
        assertEquals(2, QueueAdmin.of(copyDir()).size());
    }

    private File copyDir() {
        return tempDir.resolve("copy").toFile();
    }

    private File queueDir() {
        return tempDir.resolve("queue").toFile();
    }

    private static QueueConfig config(final ChecksumMode checksumMode, final boolean rollPayloadFiles) {
        return QueueConfig.configure()
                .headerRegionSize(REGION_SIZE)
                .payloadRegionSize(REGION_SIZE)
                .payloadOverlapSize(4096)
                .minHeaderFileSize(0)
                .maxHeaderFileSize(16L * REGION_SIZE)
                .minPayloadFileSize(0)
                .maxPayloadFileSize(rollPayloadFiles ? 2L * REGION_SIZE : 256L * REGION_SIZE)
                .rollPayloadFiles(rollPayloadFiles)
                .checksumMode(checksumMode)
                .toImmutableQueueConfig();
    }

    /** Creates the queue and appends entries of two appenders in turn, returning the entries */
    private static List<String> appendEntries(final File dir, final QueueConfig config) {
        final List<String> entries = new ArrayList<>();
        try (final Queue queue = Queue.open(dir, OpenMode.CREATE, config);
             final Appender appender0 = queue.createAppender();
             final Appender appender1 = queue.createAppender()) {
            for (int i = 0; i < ENTRIES; i++) {
                final String entry = "entry " + i + (i % 3 == 0 ? "" : " with a few more bytes");
                entries.add(entry);
                assertEquals(i, (i % 2 == 0 ? appender0 : appender1)
                        .append(entry.getBytes(StandardCharsets.US_ASCII)));
            }
        }
        return entries;
    }

    /** Reads all entries, checking their stored and computed checksums */
    private static List<String> readAll(final Queue queue, final boolean checksums) {
        final List<String> entries = new ArrayList<>();
        try (final IterableContext context = queue.createEntryIterator().readingFromFirst()) {
            for (final Entry entry : context) {
                final String index = "index " + entry.index();
                assertEquals(entry.storedChecksum(), entry.computeChecksum(), index);
                if (checksums) {
                    assertNotEquals(0, entry.storedChecksum(), index);
                } else {
                    assertEquals(0, entry.storedChecksum(), index);
                }
                entries.add(entry.buffer().getTextLatin1(0, entry.buffer().capacity()));
            }
        }
        return entries;
    }

    private static int acquiredIds(final File dir) {
        try (final AppenderIdPool pool = new AppenderIdPool(new QueueFiles(dir).idPoolFile())) {
            return pool.acquired();
        }
    }
}
