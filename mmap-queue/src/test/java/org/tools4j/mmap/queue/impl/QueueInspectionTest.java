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
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.queue.admin.EntryFinding;
import org.tools4j.mmap.queue.admin.QueueAdmin;
import org.tools4j.mmap.queue.admin.QueueStatus;
import org.tools4j.mmap.queue.admin.QueueStatus.Findings;
import org.tools4j.mmap.queue.admin.QueueStatus.InterruptedChange;
import org.tools4j.mmap.queue.admin.QueueStatus.SyncStatus;
import org.tools4j.mmap.queue.admin.QueueStatus.WriterState;
import org.tools4j.mmap.queue.admin.RepairStrategy;
import org.tools4j.mmap.queue.api.Appender;
import org.tools4j.mmap.queue.api.Entry;
import org.tools4j.mmap.queue.api.Index;
import org.tools4j.mmap.queue.api.Queue;
import org.tools4j.mmap.queue.config.ChecksumMode;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.SyncMode;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.tools4j.mmap.mapping.impl.Constants.REGION_SIZE_GRANULARITY;

/**
 * Unit test for {@link QueueInspection}, through {@link QueueAdminImpl}.
 */
class QueueInspectionTest {
    private static final int REGION_SIZE = (int) REGION_SIZE_GRANULARITY;
    private static final int ENTRIES = 100;
    private static final long DURABLE_INDEX = 49;

    @TempDir
    Path tempDir;

    @Test
    void statusOfCleanQueue() {
        final File dir = appendEntries(config(SyncMode.ON, ChecksumMode.ON));
        final QueueStatus status = QueueAdmin.of(dir).status();
        assertEquals(InterruptedChange.NONE, status.interruptedChange());
        assertEquals(WriterState.NONE, status.writerState());
        assertArrayEquals(new int[0], status.appenderIds());
        assertEquals(new SyncStatus(1, 1, ENTRIES - 1, false, false, true, BootIds.current(),
                BootIds.current() != null), status.syncStatus());
        assertEquals(ENTRIES, status.endIndex());
        assertEquals(new Findings(ENTRIES, ENTRIES, Map.of(), Index.NULL, true), status.findings());
        for (final RepairStrategy strategy : RepairStrategy.values()) {
            assertEquals(0, status.findings().removedBy(strategy), strategy.name());
        }
    }

    @Test
    void statusOfCrashedQueueCountsFindingsAndRemovalsWithoutChangingIt() throws IOException {
        final File dir = crashedWithInvalidEntries(config(SyncMode.ON, ChecksumMode.ON));
        final QueueStatus status = QueueAdmin.of(dir).status();
        assertEquals(new SyncStatus(2, 1, DURABLE_INDEX, false, false, false, BootIds.current(),
                BootIds.current() != null), status.syncStatus());
        assertEquals(new Findings(DURABLE_INDEX + 1, ENTRIES,
                Map.of(EntryFinding.CHECKSUM, 1L, EntryFinding.GAP, 1L), 60, true), status.findings());
        assertEquals(2, status.findings().invalid());
        assertEquals(ENTRIES - 60, status.findings().removedBy(RepairStrategy.TRUNCATE_AT_FIRST_INVALID));
        assertEquals(2, status.findings().removedBy(RepairStrategy.REMOVE_INVALID));
        assertEquals(ENTRIES - DURABLE_INDEX - 1, status.findings().removedBy(RepairStrategy.TRUNCATE_TO_DURABLE));
        assertEquals(ENTRIES - 60, QueueAdmin.of(dir).repair(RepairStrategy.TRUNCATE_AT_FIRST_INVALID),
                "status changed nothing");
    }

    @Test
    void statusWithoutChecksumsCountsUncheckedEntries() throws IOException {
        final File dir = crashedWithInvalidEntries(config(SyncMode.ON, ChecksumMode.OFF));
        final Findings findings = QueueAdmin.of(dir).status().findings();
        assertEquals(ENTRIES - DURABLE_INDEX - 2, findings.count(EntryFinding.UNCHECKED), "all but the gap");
        assertEquals(1, findings.invalid());
        assertEquals(-1, findings.removedBy(RepairStrategy.REMOVE_INVALID));
        assertEquals(ENTRIES - 70, findings.removedBy(RepairStrategy.TRUNCATE_AT_FIRST_INVALID));
    }

    @Test
    void statusWhileWriterIsAliveHasNoFindings() {
        final QueueConfig config = config(SyncMode.ON, ChecksumMode.ON);
        final File dir = appendEntries(config);
        try (final Queue queue = Queue.open(dir, OpenMode.READ_WRITE, config);
             final Appender ignored = queue.createAppender()) {
            final QueueStatus status = QueueAdmin.of(dir).status();
            assertEquals(WriterState.ALIVE, status.writerState());
            assertArrayEquals(new int[] {0}, status.appenderIds());
            assertEquals(ENTRIES, status.endIndex());
            assertNull(status.findings());
        }
    }

    @Test
    void statusOfQueueWithoutSyncingHasNoSyncStatusNorFindings() {
        final QueueStatus status = QueueAdmin.of(appendEntries(config(SyncMode.OFF, ChecksumMode.ON))).status();
        assertNull(status.syncStatus());
        assertNull(status.findings());
        assertEquals(ENTRIES, status.endIndex());
    }

    @Test
    void statusOfInterruptedRepairAndInspectionFailing() throws IOException {
        final File dir = appendEntries(config(SyncMode.ON, ChecksumMode.ON));
        final QueueFiles files = new QueueFiles(dir);
        try (final RandomAccessFile metaFile = new RandomAccessFile(files.metaFile(), "rw")) {
            QueueMetaFile.rewriteFlags(metaFile.getChannel(), QueueMetaFile.read(files), true);
        }
        final QueueAdmin admin = QueueAdmin.of(dir);
        final QueueStatus status = admin.status();
        assertEquals(InterruptedChange.REPAIR, status.interruptedChange());
        assertNull(status.syncStatus());
        assertEquals(Index.NULL, status.endIndex());
        assertNull(status.findings());
        assertThrows(IllegalStateException.class,
                () -> admin.inspect(0, (index, id, position, finding, entry) -> true));
        assertThrows(IllegalStateException.class, admin::size);
    }

    @Test
    void sizeOfQueueRequiringRecoveryAndOfEmptyQueue() {
        final QueueConfig config = config(SyncMode.ON, ChecksumMode.ON);
        final File dir = appendEntries(config);
        crash(dir);
        assertEquals(ENTRIES, QueueAdmin.of(dir).size());

        final File empty = tempDir.resolve("empty").toFile();
        Queue.open(empty, OpenMode.CREATE, config).close();
        assertEquals(0, QueueAdmin.of(empty).size());
    }

    @Test
    void inspectPassesInvalidEntriesAndGapsUntilTheInspectorStops() throws IOException {
        final File dir = crashedWithInvalidEntries(config(SyncMode.ON, ChecksumMode.ON));
        final List<String> inspected = new ArrayList<>();
        assertEquals(72, QueueAdmin.of(dir).inspect(58, (index, appenderId, position, finding, entry) -> {
            inspected.add(index + ":" + appenderId + ":" + (position >= 0) + ":" + finding + ":" +
                    (entry == null ? null : text(entry)));
            return index < 71;
        }));
        final List<String> expected = new ArrayList<>();
        for (int i = 58; i < 72; i++) {
            expected.add(i == 70 ? "70:-1:false:GAP:null" :
                    i + ":" + i % 2 + ":true:" + (i == 60 ? "CHECKSUM:" + corruptedEntry60() : "null:" + entry(i)));
        }
        assertEquals(expected, inspected);
        assertThrows(IllegalArgumentException.class, () -> QueueAdmin.of(dir).inspect(-1,
                (index, id, position, finding, entry) -> true));
    }

    @Test
    void inspectWithoutChecksumsMarksEntriesAfterTheDurableIndexUnchecked() {
        final File dir = appendEntries(config(SyncMode.ON, ChecksumMode.OFF));
        crash(dir);
        final List<String> inspected = new ArrayList<>();
        assertEquals(ENTRIES, QueueAdmin.of(dir).inspect(DURABLE_INDEX - 1, (index, id, position, finding, entry) -> {
            inspected.add(index + ":" + finding);
            return true;
        }));
        assertEquals(List.of("48:null", "49:null", "50:UNCHECKED"), inspected.subList(0, 3));
    }

    private static String entry(final int index) {
        return "entry " + index + (index % 3 == 0 ? "" : " with a few more bytes");
    }

    /** Returns the text of entry 60 with its first byte corrupted */
    private static String corruptedEntry60() {
        final byte[] bytes = entry(60).getBytes(StandardCharsets.ISO_8859_1);
        bytes[0] ^= (byte) 0xff;
        return new String(bytes, StandardCharsets.ISO_8859_1);
    }

    private static String text(final Entry entry) {
        final byte[] data = new byte[entry.buffer().capacity()];
        entry.buffer().getBytes(0, data);
        return new String(data, StandardCharsets.ISO_8859_1);
    }

    private static QueueConfig config(final SyncMode syncMode, final ChecksumMode checksumMode) {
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
                .syncMode(syncMode)
                .checksumMode(checksumMode)
                .errorListener(ErrorListener.NO_OP)
                .toImmutableQueueConfig();
    }

    /** Creates the queue and appends entries of two appenders in turn, all durable once closed */
    private File appendEntries(final QueueConfig config) {
        final File dir = tempDir.resolve("queue").toFile();
        try (final Queue queue = Queue.open(dir, OpenMode.CREATE, config);
             final Appender appender0 = queue.createAppender();
             final Appender appender1 = queue.createAppender()) {
            for (int i = 0; i < ENTRIES; i++) {
                (i % 2 == 0 ? appender0 : appender1).append(entry(i).getBytes(StandardCharsets.US_ASCII));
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
        try (final QueueSyncFile syncFile = QueueSyncFile.open(new QueueFiles(dir).syncFile(), AccessMode.READ_WRITE,
                LifecycleListener.NO_OP, ErrorListener.NO_OP)) {
            syncFile.lowerDurableIndex(DURABLE_INDEX);
            syncFile.startTerm(syncFile.fileId());
            syncFile.sync();
        }
    }
}
