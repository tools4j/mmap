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
import org.tools4j.mmap.core.internal.BootIds;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.mapping.api.ReadOnlyOpenMode;
import org.tools4j.mmap.mapping.config.MappingConfigurations;
import org.tools4j.mmap.queue.admin.EntryFinding;
import org.tools4j.mmap.queue.admin.QueueAdmin;
import org.tools4j.mmap.queue.admin.RepairDecision;
import org.tools4j.mmap.queue.admin.RepairStrategy;
import org.tools4j.mmap.queue.api.Appender;
import org.tools4j.mmap.queue.api.Entry;
import org.tools4j.mmap.queue.api.EntryHandler;
import org.tools4j.mmap.queue.api.EntryIterator;
import org.tools4j.mmap.queue.api.EntryReader;
import org.tools4j.mmap.queue.api.Index;
import org.tools4j.mmap.queue.api.IndexReader;
import org.tools4j.mmap.queue.api.IterableContext;
import org.tools4j.mmap.queue.api.Move;
import org.tools4j.mmap.queue.api.Poller;
import org.tools4j.mmap.queue.api.Queue;
import org.tools4j.mmap.queue.api.ReadingContext;
import org.tools4j.mmap.queue.api.RecoveryRequiredException;
import org.tools4j.mmap.queue.api.SyncState;
import org.tools4j.mmap.queue.config.ChecksumMode;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.RecoveryMode;
import org.tools4j.mmap.queue.config.SyncMode;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.tools4j.mmap.mapping.impl.Constants.REGION_SIZE_GRANULARITY;

/**
 * Unit test for {@link QueueRecovery}, {@link QueueRepair} and {@link QueueWriterLock}, through queues opened with
 * {@link QueueImpl}, and repaired through {@link QueueAdminImpl}.
 */
class QueueRecoveryTest {

    private static final int REGION_SIZE = (int) REGION_SIZE_GRANULARITY;
    private static final int ENTRIES = 100;
    private static final long DURABLE_INDEX = 49;
    private static final EntryHandler HANDLER_NOT_INVOKED = (index, buffer, offset, length) -> {
        throw new AssertionError("No entry expected at index " + index);
    };
    private static final EntryHandler ENTRY_COUNTED = (index, buffer, offset, length) -> Move.NEXT;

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
        try (final Queue first = open(dir, RecoveryMode.MANUAL)) {
            assertTerms(dir, 2, 1);
            assertTrue(first.toString().contains("|term=2|"), first.toString());
            try (final Queue second = open(dir, RecoveryMode.MANUAL);
                 final Queue reader = openReader(dir, OpenMode.READ_ONLY)) {
                assertTerms(dir, 2, 1);
                assertTrue(second.toString().contains("|term=2|"), second.toString());
                assertTrue(reader.toString().contains("|term=2|"), reader.toString());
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
        assertEquals(List.of("Recovered queue 'queue', as term 2 did not end cleanly: removed no entry, kept 50 " +
                "entries after durable index 49, with recovery mode MANUAL"), warnings);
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
            assertEquals(1, warnings.size(), warnings.toString());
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
        assertEquals(1, warnings.size(), warnings.toString());
        final int invalid = checksumMode == ChecksumMode.ON ? 2 : 1;
        assertTrue(warnings.get(0).contains("as term 2 did not end cleanly: removed the " + (ENTRIES - kept) +
                " entries from index " + kept + ", " + invalid + " of them invalid, kept " +
                (kept - DURABLE_INDEX - 1) + " entries after"), warnings.get(0));
    }

    @Test
    void truncatingToDurableIndex() throws IOException {
        final QueueConfig config = config(RecoveryMode.AUTO_TRUNCATE_TO_DURABLE, ChecksumMode.ON);
        final File dir = crashedWithInvalidEntries(config);
        open(dir, RecoveryMode.AUTO_TRUNCATE_TO_DURABLE).close();
        assertEquals(DURABLE_INDEX + 1, size(dir));
        assertEquals(DURABLE_INDEX, durableIndex(dir));
        assertTerms(dir, 3, 3);
        assertEquals(1, warnings.size(), warnings.toString());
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
        assertEquals(List.of(exception.getMessage()), warnings, "warned before throwing");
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
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains("removed no entry, kept 50 entries after"), warnings.get(0));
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
        assertEquals(List.of("Queue 'queue' requires recovery, as term 2 did not end cleanly: 50 entries after the " +
                "durable index, which cannot be checked without checksums, with durable index 49 and end index 100; " +
                "inspect and repair it through QueueAdmin"), warnings);
    }

    @Test
    void copyIsScannedFromTheFirstEntry() throws IOException {
        final QueueConfig config = config(RecoveryMode.AUTO_TRUNCATE_AT_FIRST_INVALID, ChecksumMode.ON);
        final File dir = appendEntries(config);
        final File copy = copyQueue(dir);
        RecoveryScanTest.corruptData(copy, config, 10);
        open(copy, RecoveryMode.AUTO_TRUNCATE_AT_FIRST_INVALID).close();
        assertEquals(10, size(copy), "invalid entry before the durable index of the original");
        assertEquals(9, durableIndex(copy), "entries kept synced");
        assertTerms(copy, 2, 2);
        assertEquals(List.of("Recovered queue 'copy', as it is a copy, made in term 1: removed the 90 entries from " +
                "index 10, 1 of them invalid, kept 10 entries, to be synced, resetting durable index 99 of the copy, " +
                "with recovery mode AUTO_TRUNCATE_AT_FIRST_INVALID"), warnings);
        try (final QueueSyncFile syncFile = openSyncFile(copy)) {
            assertEquals(syncFile.idOfFile(), syncFile.fileId(), "ID of the copy stored");
        }
        assertEquals(ENTRIES, size(dir), "original unchanged");
    }

    @Test
    void manualRecoveryOfCopyKeepsValidEntriesAndSyncsThem() throws IOException {
        final File copy = copyQueue(appendEntries(config(RecoveryMode.MANUAL, ChecksumMode.ON)));
        try (final Queue ignored = open(copy, RecoveryMode.MANUAL)) {
            assertEquals(ENTRIES, size(copy));
        }
        assertEquals(ENTRIES - 1, durableIndex(copy), "all entries synced");
        assertTerms(copy, 2, 2);
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains("removed no entry, kept 100 entries, to be synced"), warnings.get(0));
    }

    @Test
    void manualRecoveryOfCopyWithoutChecksumsFails() throws IOException {
        final File copy = copyQueue(appendEntries(config(RecoveryMode.MANUAL, ChecksumMode.OFF)));
        final RecoveryRequiredException exception = assertThrows(RecoveryRequiredException.class,
                () -> open(copy, RecoveryMode.MANUAL, ChecksumMode.OFF));
        assertEquals(Index.NULL, exception.durableIndex(), "none trusted in a copy");
        assertEquals(0, exception.invalidEntries());
        assertEquals(ENTRIES - 1, durableIndex(copy), "unchanged");
        assertEquals(List.of(exception.getMessage()), warnings);
        assertTrue(exception.getMessage().contains("as it is a copy, made in term 1: 100 entries after the durable " +
                "index"), exception.getMessage());
    }

    @Test
    void readerOfCleanQueueReadsEntries() {
        final File dir = appendEntries(config(RecoveryMode.MANUAL, ChecksumMode.ON));
        try (final Queue reader = openReader(dir, OpenMode.READ_ONLY);
             final Poller poller = reader.createPoller()) {
            assertEquals(SyncState.OK, reader.durability().syncState());
            assertEquals(ENTRIES, pollAll(poller));
        }
        assertEquals(List.of(), warnings);
    }

    @ParameterizedTest(name = "openMode={0}")
    @EnumSource(value = ReadOnlyOpenMode.class)
    void readersWaitForRecoveryByWriter(final ReadOnlyOpenMode openMode) throws IOException {
        final QueueConfig config = config(RecoveryMode.AUTO_TRUNCATE_AT_FIRST_INVALID, ChecksumMode.ON);
        final File dir = crashedWithInvalidEntries(config);
        try (final Queue reader = openReader(dir, openMode);
             final Poller poller = reader.createPoller();
             final EntryIterator iterator = reader.createEntryIterator();
             final EntryReader entryReader = reader.createEntryReader();
             final IndexReader indexReader = reader.createIndexReader()) {
            assertEquals(Poller.PENDING_RECOVERY, poller.poll(HANDLER_NOT_INVOKED));
            assertEquals(SyncState.RECOVERY_PENDING, reader.durability().syncState());
            try (final IterableContext context = iterator.readingFromFirst()) {
                assertFalse(context.iterator().hasNext());
            }
            try (final ReadingContext context = entryReader.reading(0)) {
                assertFalse(context.hasEntry());
            }
            assertEquals(Index.NULL, indexReader.lastIndex());
            assertEquals(Poller.PENDING_RECOVERY, poller.poll(HANDLER_NOT_INVOKED), "still pending");
            assertEquals(List.of("Readers of queue 'queue' wait for a writer to recover it, as term 2 did not end " +
                    "cleanly, and no writer is alive"), warnings);

            open(dir, RecoveryMode.AUTO_TRUNCATE_AT_FIRST_INVALID).close();
            assertEquals(2, warnings.size(), warnings.toString());
            assertTrue(warnings.get(1).startsWith("Recovered queue 'queue', as term 2"), warnings.get(1));
            assertEquals(SyncState.OK, reader.durability().syncState());
            assertEquals(60, pollAll(poller), "recovered entries");
            try (final IterableContext context = iterator.readingFromFirst()) {
                assertTrue(context.iterator().hasNext());
            }
            assertEquals(59, indexReader.lastIndex());
        }
    }

    @Test
    void writerRefusesToJoinWriterOfAnotherBootAndReaderWarns() throws IOException {
        assumeTrue(BootIds.current() != null);
        final File dir = appendEntries(config(RecoveryMode.MANUAL, ChecksumMode.ON));
        final UUID otherBoot = new UUID(1, 2);
        try (final Queue ignored = open(dir, RecoveryMode.MANUAL)) {
            writeBootId(dir, otherBoot);
            final IllegalStateException e = assertThrows(IllegalStateException.class,
                    () -> open(dir, RecoveryMode.MANUAL));
            assertTrue(e.getMessage().startsWith("Queue 'queue' cannot be opened for writing: a writer holds its " +
                    "writer lock, but its term 2 was started on another host, or this host before it rebooted (boot " +
                    "ID " + otherBoot + ", this host " + BootIds.current() + ")"), e.getMessage());
            assertTrue(e.getMessage().endsWith("run 'mmap-admin " + dir + " break-locks'; see " +
                    "docs/crash-recovery.md"), e.getMessage());
            assertEquals(List.of(), warnings);
            try (final Queue reader = openReader(dir, OpenMode.READ_ONLY);
                 final Poller poller = reader.createPoller()) {
                assertEquals(ENTRIES, pollAll(poller), "reads, a writer being alive");
                assertEquals(1, warnings.size(), warnings.toString());
                assertTrue(warnings.get(0).startsWith("Queue 'queue' has a writer alive, but its term 2 was started " +
                        "on another host"), warnings.get(0));
            }
        }
    }

    @Test
    void firstWriterAfterAnotherBootStartsTermWithItsBootId() throws IOException {
        final File dir = appendEntries(config(RecoveryMode.MANUAL, ChecksumMode.ON));
        writeBootId(dir, new UUID(1, 2));
        open(dir, RecoveryMode.MANUAL).close();
        assertEquals(List.of(), warnings, "clean, a reboot changes nothing");
        try (final QueueSyncFile syncFile = QueueSyncFile.open(new QueueFiles(dir).syncFile(), AccessMode.READ_ONLY,
                LifecycleListener.NO_OP, ErrorListener.NO_OP)) {
            assertEquals(BootIds.current(), syncFile.bootId());
        }
    }

    @Test
    void readerOfQueueNotCleanReadsWhileWriterIsAlive() {
        final File dir = appendEntries(config(RecoveryMode.MANUAL, ChecksumMode.ON));
        crash(dir);
        try (final Queue ignored = open(dir, RecoveryMode.MANUAL);
             final Queue reader = openReader(dir, OpenMode.READ_ONLY);
             final Poller poller = reader.createPoller()) {
            assertEquals(SyncState.OK, reader.durability().syncState());
            assertEquals(ENTRIES, pollAll(poller));
            assertEquals(1, warnings.size(), "recovery by the writer only: " + warnings);
        }
    }

    @Test
    void readerWithoutWriteAccessToLockFilesChecksEntries() throws IOException {
        final QueueConfig config = config(RecoveryMode.MANUAL, ChecksumMode.ON);
        final File dir = appendEntries(config);
        crash(dir);
        final QueueFiles files = new QueueFiles(dir);
        try {
            assertTrue(files.readerLockFile().setWritable(false));
            try (final Queue reader = openReader(dir, OpenMode.READ_ONLY);
                 final Poller poller = reader.createPoller()) {
                assertEquals(ENTRIES, pollAll(poller), "valid entries read without waiting");
            }
            assertEquals(List.of("Queue 'queue' is not clean, as term 2 did not end cleanly, and its lock files are " +
                    "not writable: checked its entries read-only, all 50 from index 50 valid"), warnings);
            RecoveryScanTest.corruptData(dir, config, 60);
            final RecoveryRequiredException exception = assertThrows(RecoveryRequiredException.class,
                    () -> openReader(dir, OpenMode.READ_ONLY));
            assertEquals(60, exception.firstInvalidIndex());
            assertEquals(exception.getMessage(), warnings.get(warnings.size() - 1), "warned before throwing");
        } finally {
            assertTrue(files.readerLockFile().setWritable(true));
        }
        assertTerms(dir, 2, 1);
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

    @Test
    void repairTruncatesAtFirstInvalidEntryAndWakesWaitingReaders() throws IOException {
        final File dir = crashedWithInvalidEntries(config(RecoveryMode.MANUAL, ChecksumMode.ON));
        assertThrows(RecoveryRequiredException.class, () -> open(dir, RecoveryMode.MANUAL));
        try (final Queue reader = openReader(dir, OpenMode.READ_ONLY);
             final Poller poller = reader.createPoller()) {
            assertEquals(Poller.PENDING_RECOVERY, poller.poll(HANDLER_NOT_INVOKED));
            assertEquals(ENTRIES - 60, QueueAdmin.of(dir).repair(RepairStrategy.TRUNCATE_AT_FIRST_INVALID));
            assertEquals(60, pollAll(poller), "read once repaired");
        }
        assertEquals(60, size(dir));
        assertEquals(59, durableIndex(dir), "entries kept synced");
        assertTerms(dir, 3, 3);
        warnings.clear();
        open(dir, RecoveryMode.MANUAL).close();
        assertEquals(List.of(), warnings, "clean, nothing to recover");
        assertEquals(0, QueueAdmin.of(dir).repair(RepairStrategy.TRUNCATE_TO_DURABLE), "clean, nothing to repair");
        assertEquals(60, size(dir));
    }

    @Test
    void repairTruncatesToDurableIndex() throws IOException {
        final File dir = crashedWithInvalidEntries(config(RecoveryMode.MANUAL, ChecksumMode.ON));
        assertEquals(ENTRIES - DURABLE_INDEX - 1, QueueAdmin.of(dir).repair(RepairStrategy.TRUNCATE_TO_DURABLE));
        assertEquals(DURABLE_INDEX + 1, size(dir));
        assertEquals(DURABLE_INDEX, durableIndex(dir));
        assertTerms(dir, 3, 3);
    }

    @Test
    void repairOfCopyWithoutChecksumsKeepsEntriesUpToTheFirstGapAndSyncsThem() throws IOException {
        final QueueConfig config = config(RecoveryMode.MANUAL, ChecksumMode.OFF);
        final File copy = copyQueue(appendEntries(config));
        RecoveryScanTest.clearHeader(copy, config, 70);
        assertEquals(ENTRIES - 70, QueueAdmin.of(copy).repair(RepairStrategy.TRUNCATE_AT_FIRST_INVALID));
        assertEquals(70, size(copy));
        assertEquals(69, durableIndex(copy), "durable index of the copy lowered to the last entry kept");
        assertTerms(copy, 2, 2);
        try (final QueueSyncFile syncFile = openSyncFile(copy)) {
            assertEquals(syncFile.idOfFile(), syncFile.fileId(), "ID of the copy stored");
        }
        open(copy, RecoveryMode.MANUAL, ChecksumMode.OFF).close();
        assertEquals(List.of(), warnings, "clean");
    }

    @Test
    void failedSyncPreventsWritersUntilRepaired() {
        final File dir = appendEntries(config(RecoveryMode.MANUAL, ChecksumMode.ON));
        try (final QueueSyncFile syncFile = openSyncFile(dir)) {
            syncFile.markFailed();
        }
        final IllegalStateException exception = assertThrows(IllegalStateException.class,
                () -> open(dir, RecoveryMode.MANUAL));
        assertEquals("Queue 'queue' cannot be opened for writing, as a sync to disk failed: fix the cause, then " +
                "repair it through QueueAdmin", exception.getMessage());
        try (final Queue reader = openReader(dir, OpenMode.READ_ONLY);
             final Poller poller = reader.createPoller()) {
            assertEquals(SyncState.FAILED, reader.durability().syncState());
            assertEquals(ENTRIES, pollAll(poller), "readers read");
        }
        assertEquals(0, QueueAdmin.of(dir).repair(RepairStrategy.TRUNCATE_AT_FIRST_INVALID));
        try (final Queue queue = open(dir, RecoveryMode.MANUAL)) {
            assertEquals(SyncState.OK, queue.durability().syncState());
        }
        assertEquals(List.of(), warnings);
    }

    @Test
    void failedSyncPreventsWritersFromJoining() {
        final File dir = appendEntries(config(RecoveryMode.MANUAL, ChecksumMode.ON));
        try (final Queue ignored = open(dir, RecoveryMode.MANUAL)) {
            try (final QueueSyncFile syncFile = openSyncFile(dir)) {
                syncFile.markFailed();
            }
            assertThrows(IllegalStateException.class, () -> open(dir, RecoveryMode.MANUAL));
            final IllegalStateException exception = assertThrows(IllegalStateException.class,
                    () -> QueueAdmin.of(dir).repair(RepairStrategy.TRUNCATE_AT_FIRST_INVALID));
            assertTrue(exception.getMessage().startsWith("Queue 'queue' is open for writing"), exception.getMessage());
        }
    }

    @Test
    void repairOfQueueWithoutSyncingCannotTruncateToDurableIndex() {
        final File dir = appendEntries(QueueConfig.configure(config(RecoveryMode.MANUAL, ChecksumMode.OFF))
                .syncMode(SyncMode.OFF).toImmutableQueueConfig());
        final QueueAdmin admin = QueueAdmin.of(dir);
        assertThrows(IllegalStateException.class, () -> admin.repair(RepairStrategy.TRUNCATE_TO_DURABLE));
        assertEquals(0, admin.repair(RepairStrategy.TRUNCATE_AT_FIRST_INVALID));
        assertEquals(ENTRIES, size(dir));
    }

    @Test
    void repairRemovesInvalidEntriesMovingLaterOnesDown() throws IOException {
        final File dir = crashedWithInvalidEntries(config(RecoveryMode.MANUAL, ChecksumMode.ON));
        assertEquals(2, QueueAdmin.of(dir).repair(RepairStrategy.REMOVE_INVALID));
        assertEquals(ENTRIES - 2, size(dir));
        assertEquals(ENTRIES - 3, durableIndex(dir), "entries kept synced");
        assertTerms(dir, 3, 3);
        assertFalse(new QueueFiles(dir).repairJournalFile().exists(), "journal deleted");
        assertEquals(entriesWithout(60, 70), entries(dir));
        assertEquals(ENTRIES - 2, QueueAdmin.of(dir).validateChecksums(index -> fail("invalid entry " + index)),
                "checksums stored for the new indices");
        open(dir, RecoveryMode.MANUAL).close();
        assertEquals(List.of(), warnings, "clean");
    }

    @Test
    void repairCannotRemoveInvalidEntriesWithoutChecksums() throws IOException {
        final File dir = crashedWithInvalidEntries(config(RecoveryMode.MANUAL, ChecksumMode.OFF));
        assertThrows(IllegalStateException.class, () -> QueueAdmin.of(dir).repair(RepairStrategy.REMOVE_INVALID));
        assertEquals(ENTRIES, size(dir));
    }

    @Test
    void repairAsksDeciderForInvalidEntries() throws IOException {
        final File dir = crashedWithInvalidEntries(config(RecoveryMode.MANUAL, ChecksumMode.ON));
        final List<String> asked = new ArrayList<>();
        assertEquals(1, QueueAdmin.of(dir).repair((index, finding, entry) -> {
            asked.add(index + ":" + finding + ":" + (entry == null ? null : entry.index()));
            return finding == EntryFinding.CHECKSUM ? RepairDecision.KEEP : RepairDecision.REMOVE;
        }));
        assertEquals(List.of("60:CHECKSUM:60", "70:GAP:null"), asked);
        final List<String> expected = entriesWithout(70);
        expected.set(60, entries(dir).get(60));
        assertEquals(expected, entries(dir), "corrupt entry kept");
        assertEquals(ENTRIES - 1, QueueAdmin.of(dir).validateChecksums(index -> fail("invalid entry " + index)),
                "checksum of the entry kept stored anew");
        open(dir, RecoveryMode.MANUAL).close();
    }

    @Test
    void repairWithoutChecksumsAsksDeciderForEveryEntryAfterTheDurableIndex() throws IOException {
        final File dir = crashedWithInvalidEntries(config(RecoveryMode.MANUAL, ChecksumMode.OFF));
        final List<String> asked = new ArrayList<>();
        assertEquals(2, QueueAdmin.of(dir).repair((index, finding, entry) -> {
            asked.add(index + ":" + finding);
            assertEquals(finding == EntryFinding.UNCHECKED, entry != null, "entry passed if it has data");
            return index == 60 || finding == EntryFinding.GAP ? RepairDecision.REMOVE : RepairDecision.KEEP;
        }));
        assertEquals(IntStream.range((int) DURABLE_INDEX + 1, ENTRIES)
                .mapToObj(i -> i + ":" + (i == 70 ? EntryFinding.GAP : EntryFinding.UNCHECKED))
                .collect(Collectors.toList()), asked);
        assertEquals(entriesWithout(60, 70), entries(dir, ChecksumMode.OFF));
        open(dir, RecoveryMode.MANUAL, ChecksumMode.OFF).close();
        assertEquals(List.of(), warnings, "clean");
    }

    @Test
    void repairChangesNothingIfDeciderAbortsOrKeepsGap() throws IOException {
        final File dir = crashedWithInvalidEntries(config(RecoveryMode.MANUAL, ChecksumMode.ON));
        final QueueAdmin admin = QueueAdmin.of(dir);
        assertEquals(0, admin.repair((index, finding, entry) ->
                finding == EntryFinding.GAP ? RepairDecision.ABORT : RepairDecision.REMOVE));
        assertThrows(IllegalArgumentException.class, () -> admin.repair((index, finding, entry) ->
                finding == EntryFinding.GAP ? RepairDecision.KEEP : RepairDecision.REMOVE));
        assertEquals(ENTRIES, size(dir));
        assertEquals(DURABLE_INDEX, durableIndex(dir));
        assertThrows(RecoveryRequiredException.class, () -> open(dir, RecoveryMode.MANUAL), "still to be repaired");
    }

    @Test
    void interruptedRepairIsCompletedFromItsJournal() throws IOException {
        final QueueConfig config = config(RecoveryMode.MANUAL, ChecksumMode.ON);
        final File dir = crashedWithInvalidEntries(config);
        final QueueFiles files = new QueueFiles(dir);
        final QueueConfig layoutConfig = QueueLayoutConfigs.applyLayout(config, QueueMetaFile.read(files));
        final IllegalStateException crash = new IllegalStateException("crash");
        assertThrows(IllegalStateException.class, () -> QueueRepair.repair(files, layoutConfig,
                RepairStrategy.REMOVE_INVALID, () -> {
                    markRepairing(files);
                    throw crash;
                }, () -> fail("not cleared")));
        assertTrue(files.repairJournalFile().exists(), "journal written");
        final IllegalStateException exception = assertThrows(IllegalStateException.class,
                () -> open(dir, RecoveryMode.MANUAL));
        assertTrue(exception.getMessage().contains("is being repaired"), exception.getMessage());
        assertThrows(IllegalStateException.class, () -> openReader(dir, OpenMode.READ_ONLY));
        assertEquals(0, QueueAdmin.of(dir).repair(RepairStrategy.TRUNCATE_AT_FIRST_INVALID),
                "completed first, then nothing left to repair");
        assertFalse(files.repairJournalFile().exists(), "journal deleted");
        assertEquals(entriesWithout(60, 70), entries(dir));
        assertEquals(ENTRIES - 3, durableIndex(dir));
        open(dir, RecoveryMode.MANUAL).close();
        assertEquals(List.of(), warnings, "clean");
    }

    @Test
    void repairJournalSpansRegions() throws IOException {
        final int entries = (int) (4 * REGION_SIZE_GRANULARITY / Long.BYTES);
        final QueueConfig config = config(RecoveryMode.MANUAL, ChecksumMode.ON);
        final File dir = appendEntries(config, entries);
        crash(dir);
        RecoveryScanTest.corruptData(dir, config, 60);
        final String regionSize = System.getProperty(MappingConfigurations.REGION_SIZE_PROPERTY);
        System.setProperty(MappingConfigurations.REGION_SIZE_PROPERTY, String.valueOf(REGION_SIZE_GRANULARITY));
        try {
            assertEquals(1, QueueAdmin.of(dir).repair(RepairStrategy.REMOVE_INVALID));
        } finally {
            if (regionSize == null) {
                System.clearProperty(MappingConfigurations.REGION_SIZE_PROPERTY);
            } else {
                System.setProperty(MappingConfigurations.REGION_SIZE_PROPERTY, regionSize);
            }
        }
        assertEquals(entries - 1, size(dir));
        assertEquals(entries - 1, QueueAdmin.of(dir).validateChecksums(index -> fail("invalid entry " + index)));
        final List<String> read = entries(dir);
        assertEquals(entry(59), read.get(59));
        assertEquals(entry(61), read.get(60), "moved down");
        assertEquals(entry(entries - 1), read.get(entries - 2));
    }

    @Test
    void repairAfterFailedSyncKeepsValidEntriesAfterTheDurableIndex() {
        final File dir = appendEntries(config(RecoveryMode.MANUAL, ChecksumMode.ON));
        crash(dir);
        try (final QueueSyncFile syncFile = openSyncFile(dir)) {
            syncFile.markFailed();
        }
        assertEquals(0, QueueAdmin.of(dir).repair(RepairStrategy.TRUNCATE_AT_FIRST_INVALID));
        assertEquals(ENTRIES - 1, durableIndex(dir), "entries written once more and synced");
        assertEquals(entriesWithout(), entries(dir));
        try (final Queue queue = open(dir, RecoveryMode.MANUAL)) {
            assertEquals(SyncState.OK, queue.durability().syncState());
        }
        assertEquals(List.of(), warnings);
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
                //no warnings of slow syncing, as on CI runners, only those of recovery
                .durabilityConfig(durability -> durability.recoveryMode(recoveryMode)
                        .maxSyncLag(0, TimeUnit.NANOSECONDS)
                        .maxSyncRoundTime(0, TimeUnit.NANOSECONDS))
                .errorListener(errorListener)
                .toImmutableQueueConfig();
    }

    private Queue openReader(final File dir, final OpenMode openMode) {
        return Queue.open(dir, openMode, config(RecoveryMode.MANUAL, ChecksumMode.ON));
    }

    /** Polls all entries up to the end of the queue, and returns their number */
    private static int pollAll(final Poller poller) {
        int entries = 0;
        int result;
        while ((result = poller.poll(ENTRY_COUNTED)) != Poller.PENDING_NEXT) {
            assertTrue(result > 0, "poll result " + result);
            if (result == Poller.ENTRY_POLLED) {
                entries++;
            }
        }
        return entries;
    }

    private Queue open(final File dir, final RecoveryMode recoveryMode) {
        return open(dir, recoveryMode, ChecksumMode.ON);
    }

    private Queue open(final File dir, final RecoveryMode recoveryMode, final ChecksumMode checksumMode) {
        return Queue.open(dir, OpenMode.READ_WRITE, config(recoveryMode, checksumMode));
    }

    /** Writes the given boot ID to the sync file, as if a writer of another host or boot started the term */
    private static void writeBootId(final File dir, final UUID bootId) throws IOException {
        try (final RandomAccessFile file = new RandomAccessFile(new QueueFiles(dir).syncFile(), "rw")) {
            final ByteBuffer bytes = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
                    .putLong(bootId.getMostSignificantBits()).putLong(bootId.getLeastSignificantBits()).flip();
            assertEquals(16, file.getChannel().write(bytes, 48));
        }
    }

    /** Creates the queue and appends entries of two appenders in turn, all durable once closed */
    private File appendEntries(final QueueConfig config) {
        return appendEntries(config, ENTRIES);
    }

    private File appendEntries(final QueueConfig config, final int entries) {
        final File dir = tempDir.resolve("queue").toFile();
        try (final Queue queue = Queue.open(dir, OpenMode.CREATE, config);
             final Appender appender0 = queue.createAppender();
             final Appender appender1 = queue.createAppender()) {
            for (int i = 0; i < entries; i++) {
                assertEquals(i, (i % 2 == 0 ? appender0 : appender1)
                        .append(entry(i).getBytes(StandardCharsets.US_ASCII)));
            }
        }
        return dir;
    }

    /** Copies the queue file by file to a new directory, as a copy of a queue closed cleanly */
    private File copyQueue(final File dir) throws IOException {
        final File copy = tempDir.resolve("copy").toFile();
        assertTrue(copy.mkdir());
        for (final File file : QueueFiles.listFilesAndLockFiles(dir)) {
            Files.copy(file.toPath(), new File(copy, file.getName().replaceFirst("^queue_", "copy_")).toPath());
        }
        return copy;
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

    private static String entry(final int index) {
        return "entry " + index + (index % 3 == 0 ? "" : " with a few more bytes");
    }

    /** Returns the entries appended, without those at the given indices */
    private static List<String> entriesWithout(final int... indices) {
        return IntStream.range(0, ENTRIES)
                .filter(i -> IntStream.of(indices).noneMatch(removed -> removed == i))
                .mapToObj(QueueRecoveryTest::entry)
                .collect(Collectors.toList());
    }

    private List<String> entries(final File dir) {
        return entries(dir, ChecksumMode.ON);
    }

    private List<String> entries(final File dir, final ChecksumMode checksumMode) {
        final List<String> entries = new ArrayList<>();
        try (final Queue queue = Queue.open(dir, OpenMode.READ_ONLY, config(RecoveryMode.MANUAL, checksumMode));
             final EntryIterator iterator = queue.createEntryIterator();
             final IterableContext context = iterator.readingFromFirst()) {
            for (final Entry entry : context) {
                final byte[] data = new byte[entry.buffer().capacity()];
                entry.buffer().getBytes(0, data);
                entries.add(new String(data, StandardCharsets.US_ASCII));
            }
        }
        return entries;
    }

    private static void markRepairing(final QueueFiles files) {
        try (final RandomAccessFile metaFile = new RandomAccessFile(files.metaFile(), "rw")) {
            QueueMetaFile.rewriteFlags(metaFile.getChannel(), QueueMetaFile.read(files), true);
        } catch (final IOException e) {
            throw new IllegalStateException(e);
        }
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

    /** Returns the index after the last header, also of a queue that is not clean, which readers do not read */
    private long size(final File dir) {
        return RecoveryScan.scan(new QueueFiles(dir), config(RecoveryMode.MANUAL, ChecksumMode.OFF), Index.FIRST,
                (index, defect) -> {}).endIndex();
    }
}
