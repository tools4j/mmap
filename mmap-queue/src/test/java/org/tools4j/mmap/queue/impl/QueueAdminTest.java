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
import org.junit.jupiter.params.provider.ValueSource;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.mapping.impl.RollingFiles;
import org.tools4j.mmap.queue.api.Appender;
import org.tools4j.mmap.queue.api.Entry;
import org.tools4j.mmap.queue.api.EntryHeader;
import org.tools4j.mmap.queue.api.IterableContext;
import org.tools4j.mmap.queue.api.Queue;
import org.tools4j.mmap.queue.api.QueueAdmin;
import org.tools4j.mmap.queue.config.ChecksumMode;
import org.tools4j.mmap.queue.config.QueueConfig;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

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
    void appendersOfQueueOpenedBeforeUseTheNewChecksumMode() {
        final File dir = queueDir();
        try (final Queue queue = Queue.open(dir, OpenMode.CREATE, config(ChecksumMode.OFF, true))) {
            final QueueAdmin admin = QueueAdmin.of(dir);
            admin.enableChecksums();
            try (final Appender appender = queue.createAppender()) {
                appender.append("appended after enabling".getBytes(StandardCharsets.US_ASCII));
            }
            assertEquals(ChecksumMode.OFF, queue.layout().checksumMode(), "layout of the queue opened before");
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
    void openAppenderPreventsChangesUntilItsIdIsReleased() {
        final File dir = queueDir();
        try (final Queue queue = Queue.open(dir, OpenMode.CREATE, config(ChecksumMode.OFF, true));
             final Appender appender = queue.createAppender()) {
            final QueueAdmin admin = QueueAdmin.of(dir);
            final IllegalStateException exception = assertThrows(IllegalStateException.class,
                    admin::enableChecksums);
            assertTrue(exception.getMessage().contains("Appender IDs [0] are held"), exception.getMessage());
            assertEquals(ChecksumMode.OFF, admin.layout().checksumMode());
            //the IDs the failed operation acquired were released, the appender's ID is still held
            assertEquals(1, acquiredIds(dir));
            appender.append(new byte[8]);
            //released, as if the appender had crashed
            assertArrayEquals(new int[]{0}, admin.releaseAllAppenderIds());
            assertArrayEquals(new int[0], admin.releaseAllAppenderIds(), "none held");
            admin.enableChecksums();
            assertEquals(ChecksumMode.ON, admin.layout().checksumMode());
            assertEquals(0, acquiredIds(dir));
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
    void adminHoldsNoIdsBetweenOperations() {
        final File dir = queueDir();
        try (final Queue queue = Queue.open(dir, OpenMode.CREATE, config(ChecksumMode.OFF, true))) {
            final QueueAdmin admin = QueueAdmin.of(dir);
            admin.enableChecksums();
            assertEquals(0, acquiredIds(dir));
            queue.createAppender().close();
        }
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
        final QueueConfig largeOverlap = QueueConfig.configure(config(ChecksumMode.ON, false))
                .payloadOverlapSize(REGION_SIZE)
                .toImmutableQueueConfig();
        try (final Queue queue = Queue.open(dir, OpenMode.CREATE, largeOverlap);
             final Appender appender = queue.createAppender()) {
            appender.append(new byte[REGION_SIZE + 4096]);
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
