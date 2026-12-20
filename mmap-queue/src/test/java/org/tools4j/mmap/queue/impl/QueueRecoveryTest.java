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
import org.tools4j.mmap.core.base.Describable;
import org.tools4j.mmap.core.base.ErrorListener;
import org.tools4j.mmap.core.base.LifecycleListener;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.queue.api.Appender;
import org.tools4j.mmap.queue.api.Index;
import org.tools4j.mmap.queue.api.IndexReader;
import org.tools4j.mmap.queue.api.Queue;
import org.tools4j.mmap.queue.api.RecoveryRequiredException;
import org.tools4j.mmap.queue.config.ChecksumMode;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.RecoveryMode;
import org.tools4j.mmap.queue.config.SyncMode;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.tools4j.mmap.mapping.impl.Constants.REGION_SIZE_GRANULARITY;

/**
 * Unit test for {@link QueueRecovery} and {@link QueueWriterLock}, through queues opened for writing with
 * {@link QueueImpl}.
 */
class QueueRecoveryTest {

    private static final int REGION_SIZE = (int) REGION_SIZE_GRANULARITY;
    private static final int ENTRIES = 100;
    private static final long DURABLE_INDEX = 49;

    @TempDir
    Path tempDir;

    private final List<String> warnings = new ArrayList<>();
    private final ErrorListener errorListener = new ErrorListener() {
        @Override
        public void onWarning(final Describable source, final CharSequence message) {
            warnings.add(message.toString());
        }
    };

    @Test
    void firstWriterStartsTermAndLastWriterEndsIt() {
        final File dir = appendEntries(config(RecoveryMode.MANUAL, ChecksumMode.ON));
        assertTerms(dir, 1, 1);
        assertEquals(ENTRIES - 1, durableIndex(dir));
        try (final Queue ignored = open(dir, RecoveryMode.MANUAL)) {
            assertTerms(dir, 2, 1);
            try (final Queue ignoredSecond = open(dir, RecoveryMode.MANUAL)) {
                assertTerms(dir, 2, 1);
            }
            assertTerms(dir, 2, 1);
        }
        assertTerms(dir, 2, 2);
        assertEquals(List.of(), warnings);
    }

    @Test
    void lastWriterLeavesTermOpenUnlessAllEntriesAreDurable() {
        final File dir = appendEntries(config(RecoveryMode.MANUAL, ChecksumMode.ON));
        try (final Queue ignored = open(dir, RecoveryMode.MANUAL);
             final QueueSyncFile syncFile = openSyncFile(dir)) {
            syncFile.lowerDurableIndex(DURABLE_INDEX);
        }
        assertTerms(dir, 2, 1);
        try (final Queue ignored = open(dir, RecoveryMode.MANUAL)) {
            assertTerms(dir, 3, 1);
        }
        assertTerms(dir, 3, 3);
        assertEquals(ENTRIES - 1, durableIndex(dir), "valid entries kept are synced");
        assertEquals(List.of(), warnings);
    }

    @Test
    void firstWriterReleasesAppenderIdsOfWritersEndedWithoutClosing() {
        final File dir = appendEntries(config(RecoveryMode.MANUAL, ChecksumMode.ON));
        final File idPoolFile = new QueueFiles(dir).idPoolFile();
        try (final AppenderIdPool idPool = new AppenderIdPool(idPoolFile)) {
            idPool.acquire();
            idPool.acquire();
        }
        try (final Queue ignored = open(dir, RecoveryMode.MANUAL);
             final AppenderIdPool idPool = new AppenderIdPool(idPoolFile)) {
            assertEquals(0, idPool.acquired());
            assertEquals(1, warnings.size());
            assertTrue(warnings.get(0).startsWith("Released appender IDs [0, 1] of queue"), warnings.get(0));
            assertEquals(0, idPool.acquire());
            try (final Queue ignoredSecond = open(dir, RecoveryMode.MANUAL)) {
                assertEquals(1, idPool.acquired(), "not the first writer");
            }
        }
    }

    @Test
    void recreatingQueueFailsWhileItIsOpenForWriting() {
        final QueueConfig config = config(RecoveryMode.MANUAL, ChecksumMode.ON);
        final File dir = appendEntries(config);
        try (final Queue ignored = open(dir, RecoveryMode.MANUAL)) {
            assertThrows(IllegalStateException.class, () -> Queue.open(dir, OpenMode.RECREATE, config));
        }
        Queue.open(dir, OpenMode.RECREATE, config).close();
        assertEquals(0, size(dir));
    }

    @ParameterizedTest(name = "checksumMode={0}")
    @EnumSource(value = ChecksumMode.class, names = {"ON", "OFF"})
    void truncatingAtFirstInvalidEntry(final ChecksumMode checksumMode) throws IOException {
        final QueueConfig config = config(RecoveryMode.AUTO_TRUNCATE_AT_FIRST_INVALID, checksumMode);
        final File dir = crashedWithInvalidEntries(config);
        open(dir, RecoveryMode.AUTO_TRUNCATE_AT_FIRST_INVALID, checksumMode).close();
        final long kept = checksumMode == ChecksumMode.ON ? 60 : 70;
        assertEquals(kept, size(dir), "up to the first invalid entry, the gap without checksums");
        assertEquals(kept - 1, durableIndex(dir), "entries kept synced");
        assertTerms(dir, 3, 3);
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).contains("removing the " + (ENTRIES - kept) + " entries from index " + kept),
                warnings.get(0));
    }

    @Test
    void truncatingToDurableIndex() throws IOException {
        final QueueConfig config = config(RecoveryMode.AUTO_TRUNCATE_TO_DURABLE, ChecksumMode.ON);
        final File dir = crashedWithInvalidEntries(config);
        open(dir, RecoveryMode.AUTO_TRUNCATE_TO_DURABLE).close();
        assertEquals(DURABLE_INDEX + 1, size(dir));
        assertEquals(DURABLE_INDEX, durableIndex(dir));
        assertTerms(dir, 3, 3);
        assertEquals(1, warnings.size());
    }

    @Test
    void manualRecoveryFailsWithoutChangesIfEntriesWouldBeRemoved() throws IOException {
        final QueueConfig config = config(RecoveryMode.MANUAL, ChecksumMode.ON);
        final File dir = crashedWithInvalidEntries(config);
        final RecoveryRequiredException exception = assertThrows(RecoveryRequiredException.class,
                () -> open(dir, RecoveryMode.MANUAL));
        assertEquals(DURABLE_INDEX, exception.durableIndex());
        assertEquals(ENTRIES, exception.endIndex());
        assertEquals(2, exception.invalidEntries());
        assertEquals(60, exception.firstInvalidIndex());
        assertEquals(ENTRIES, size(dir), "unchanged, gap included");
        assertEquals(DURABLE_INDEX, durableIndex(dir));
        assertTerms(dir, 2, 1);
        assertEquals(List.of(), warnings);
        open(dir, RecoveryMode.AUTO_TRUNCATE_AT_FIRST_INVALID).close();
        assertEquals(60, size(dir), "recovered by the next writer, the locks having been released");
    }

    @Test
    void manualRecoveryKeepsValidEntries() {
        final File dir = appendEntries(config(RecoveryMode.MANUAL, ChecksumMode.ON));
        crash(dir);
        open(dir, RecoveryMode.MANUAL).close();
        assertEquals(ENTRIES, size(dir));
        assertEquals(ENTRIES - 1, durableIndex(dir));
        assertTerms(dir, 3, 3);
        assertEquals(List.of(), warnings);
    }

    @Test
    void manualRecoveryWithoutChecksumsFailsIfThereAreEntriesAfterTheDurableIndex() {
        final File dir = appendEntries(config(RecoveryMode.MANUAL, ChecksumMode.OFF));
        crash(dir);
        final RecoveryRequiredException exception = assertThrows(RecoveryRequiredException.class,
                () -> open(dir, RecoveryMode.MANUAL, ChecksumMode.OFF));
        assertEquals(0, exception.invalidEntries());
        assertEquals(Index.NULL, exception.firstInvalidIndex());
        assertEquals(ENTRIES, size(dir));
    }

    @Test
    void copyIsScannedFromTheFirstEntry() throws IOException {
        final QueueConfig config = config(RecoveryMode.AUTO_TRUNCATE_AT_FIRST_INVALID, ChecksumMode.ON);
        final File dir = appendEntries(config);
        final File copy = tempDir.resolve("copy").toFile();
        assertTrue(copy.mkdir());
        for (final File file : QueueFiles.listFilesAndLockFiles(dir)) {
            Files.copy(file.toPath(), new File(copy, file.getName().replaceFirst("^queue_", "copy_")).toPath());
        }
        RecoveryScanTest.corruptData(copy, config, 10);
        open(copy, RecoveryMode.AUTO_TRUNCATE_AT_FIRST_INVALID).close();
        assertEquals(10, size(copy), "invalid entry before the durable index");
        assertEquals(9, durableIndex(copy), "lowered to the entries kept");
        assertTerms(copy, 2, 2);
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).contains(", a copy, by removing the 90 entries from index 10"), warnings.get(0));
        try (final QueueSyncFile syncFile = openSyncFile(copy)) {
            assertEquals(syncFile.idOfFile(), syncFile.fileId(), "ID of the copy stored");
        }
        assertEquals(ENTRIES, size(dir), "original unchanged");
    }

    @Test
    void queueWithoutSyncingHasNoTerms() {
        final File dir = appendEntries(QueueConfig.configure(config(RecoveryMode.MANUAL, ChecksumMode.OFF))
                .syncMode(SyncMode.OFF).toImmutableQueueConfig());
        assertFalse(new QueueFiles(dir).syncFile().exists());
        try (final Queue ignored = Queue.open(dir, OpenMode.READ_WRITE)) {
            assertEquals(ENTRIES, size(dir));
        }
    }

    private QueueConfig config(final RecoveryMode recoveryMode, final ChecksumMode checksumMode) {
        return QueueConfig.configure()
                .headerRegionSize(REGION_SIZE)
                .payloadRegionSize(REGION_SIZE)
                .payloadOverlapSize(4096)
                .minHeaderFileSize(0)
                .maxHeaderFileSize(16L * REGION_SIZE)
                .rollHeaderFile(false)
                .minPayloadFileSize(0)
                .maxPayloadFileSize(16L * REGION_SIZE)
                .rollPayloadFiles(false)
                .syncMode(SyncMode.ON)
                .checksumMode(checksumMode)
                .durabilityConfig(durability -> durability.recoveryMode(recoveryMode))
                .errorListener(errorListener)
                .toImmutableQueueConfig();
    }

    private Queue open(final File dir, final RecoveryMode recoveryMode) {
        return open(dir, recoveryMode, ChecksumMode.ON);
    }

    private Queue open(final File dir, final RecoveryMode recoveryMode, final ChecksumMode checksumMode) {
        return Queue.open(dir, OpenMode.READ_WRITE, config(recoveryMode, checksumMode));
    }

    /** Creates the queue and appends entries of two appenders in turn, all durable once closed */
    private File appendEntries(final QueueConfig config) {
        final File dir = tempDir.resolve("queue").toFile();
        try (final Queue queue = Queue.open(dir, OpenMode.CREATE, config);
             final Appender appender0 = queue.createAppender();
             final Appender appender1 = queue.createAppender()) {
            for (int i = 0; i < ENTRIES; i++) {
                final String entry = "entry " + i + (i % 3 == 0 ? "" : " with a few more bytes");
                assertEquals(i, (i % 2 == 0 ? appender0 : appender1)
                        .append(entry.getBytes(StandardCharsets.US_ASCII)));
            }
        }
        return dir;
    }

    /**
     * Creates the queue as if a writer crashed after the durable index, with a checksum failure at index 60 and a gap
     * at index 70
     */
    private File crashedWithInvalidEntries(final QueueConfig config) throws IOException {
        final File dir = appendEntries(config);
        crash(dir);
        RecoveryScanTest.corruptData(dir, config, 60);
        RecoveryScanTest.clearHeader(dir, config, 70);
        return dir;
    }

    /** Leaves the queue as a writer crashing after the durable index would: its term open */
    private static void crash(final File dir) {
        try (final QueueSyncFile syncFile = openSyncFile(dir)) {
            syncFile.lowerDurableIndex(DURABLE_INDEX);
            syncFile.startTerm(syncFile.fileId());
            syncFile.sync();
        }
    }

    private static QueueSyncFile openSyncFile(final File dir) {
        return QueueSyncFile.open(new QueueFiles(dir).syncFile(), AccessMode.READ_WRITE, LifecycleListener.NO_OP,
                ErrorListener.NO_OP);
    }

    private static void assertTerms(final File dir, final long term, final long closedTerm) {
        try (final QueueSyncFile syncFile = openSyncFile(dir)) {
            assertEquals(term, syncFile.term(), "term");
            assertEquals(closedTerm, syncFile.closedTerm(), "closed term");
        }
    }

    private static long durableIndex(final File dir) {
        try (final QueueSyncFile syncFile = openSyncFile(dir)) {
            return syncFile.visibleIndex();
        }
    }

    private static long size(final File dir) {
        try (final Queue queue = Queue.open(dir, OpenMode.READ_ONLY);
             final IndexReader indexReader = queue.createIndexReader()) {
            return indexReader.size();
        }
    }
}
