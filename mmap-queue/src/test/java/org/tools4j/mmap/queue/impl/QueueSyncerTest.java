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
import org.tools4j.mmap.core.base.Describable;
import org.tools4j.mmap.core.base.ErrorListener;
import org.tools4j.mmap.core.base.LifecycleListener;
import org.tools4j.mmap.mapping.api.FixedMutableMapping;
import org.tools4j.mmap.mapping.api.Mappings;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.queue.api.Appender;
import org.tools4j.mmap.queue.api.Index;
import org.tools4j.mmap.queue.api.Queue;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.SyncMode;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.tools4j.mmap.mapping.impl.Constants.REGION_SIZE_GRANULARITY;

/**
 * Unit test for {@link QueueSyncer}.
 */
class QueueSyncerTest {
    private static final int REGION_SIZE = (int) REGION_SIZE_GRANULARITY;
    private static final QueueConfig CONFIG = QueueConfig.configure()
            .syncMode(SyncMode.ON)
            .headerRegionSize(REGION_SIZE)
            .payloadRegionSize(REGION_SIZE)
            .payloadOverlapSize(4096)
            .minHeaderFileSize(0)
            .maxHeaderFileSize(4L * REGION_SIZE)
            .minPayloadFileSize(0)
            .maxPayloadFileSize(4L * REGION_SIZE)
            .rollHeaderFile(true)
            .rollPayloadFiles(true)
            .lifecycleListener(LifecycleListener.NO_OP)
            .errorListener(ErrorListener.NO_OP)
            .toImmutableQueueConfig();

    @TempDir
    Path tempDir;

    private static final String FALLS_BEHIND = "Syncing falls behind: more entries were committed since the last " +
            "sync than several sync rounds sync; sync more often, with a shorter sync interval or more frequent sync " +
            "requests";
    private static final String CAUGHT_UP = "Syncing caught up: all committed entries are synced";
    private final List<String> warnings = new ArrayList<>();
    private long nanos;
    private final ErrorListener warningRecorder = new ErrorListener() {
        @Override
        public void onWarning(final Describable source, final CharSequence message) {
            warnings.add(message.toString());
        }
    };

    private File dir() {
        return tempDir.resolve("queue").toFile();
    }

    private QueueSyncer syncer(final long roundLimit) {
        return syncer(CONFIG, roundLimit);
    }

    private QueueSyncer syncer(final QueueConfig config, final long roundLimit) {
        return new QueueSyncer(new QueueFiles(dir()), config, warningRecorder, roundLimit, () -> nanos);
    }

    @Test
    void syncsNothingBeforeFirstEntry() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final QueueSyncer syncer = syncer(QueueSyncer.ROUND_LIMIT)) {
            assertFalse(syncer.sync());
            assertEquals(Index.NULL, syncer.durableIndex());
            try (final Appender ignored = queue.createAppender()) {
                assertFalse(syncer.sync());
                assertEquals(Index.NULL, syncer.durableIndex(), "header file, but no entry");
            }
            assertEquals(Index.NULL, syncer.durableIndex());
        }
    }

    @Test
    void syncsAllCommittedEntriesOfSeveralAppendersAcrossRolledFiles() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender first = queue.createAppender();
             final Appender second = queue.createAppender();
             final QueueSyncer syncer = syncer(QueueSyncer.ROUND_LIMIT)) {
            final byte[] data = new byte[1000];
            for (int i = 0; i < 100; i++) {
                (i % 3 == 0 ? second : first).append(data);
            }
            assertFalse(syncer.sync());
            assertEquals(99, syncer.durableIndex());
            assertFalse(syncer.sync());
            assertEquals(99, syncer.durableIndex(), "nothing new");
            //rolls the payload files of both appenders, 4 regions each
            for (int i = 0; i < 300; i++) {
                (i % 2 == 0 ? second : first).append(data);
            }
            assertTrue(new File(dir(), "queue_dat_0_1.mmq").exists());
            assertFalse(syncer.sync());
            assertEquals(399, syncer.durableIndex());
        }
        assertEquals(399, persistedIndex());
    }

    @Test
    void roundStopsAtRoundLimitAndWarnsWhenFallingBehind() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender appender = queue.createAppender();
             final QueueSyncer syncer = syncer(32)) {
            for (int i = 0; i < 20; i++) {
                appender.append(new byte[8]);//16 payload bytes each, so 3 entries per round
            }
            for (int round = 0; round < 6; round++) {
                assertTrue(syncer.sync());
                assertEquals(round * 3 + 2, syncer.durableIndex());
                assertEquals(round < 3 ? List.of() : List.of(FALLS_BEHIND), warnings, "round " + round);
            }
            assertFalse(syncer.sync());
            assertEquals(19, syncer.durableIndex());
            assertEquals(List.of(FALLS_BEHIND, CAUGHT_UP), warnings);
            assertFalse(syncer.sync());
            assertEquals(19, syncer.durableIndex());
            assertEquals(2, warnings.size());
        }
    }

    @Test
    void warnsOfFallingBehindAtMostOncePerQuietPeriodWithEpisodesNotWarned() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender appender = queue.createAppender();
             final QueueSyncer syncer = syncer(0)) {
            syncPeak(appender, syncer, QueueSyncer.ROUNDS_BEHIND + 1);
            assertEquals(List.of(FALLS_BEHIND, CAUGHT_UP), warnings);
            nanos += QueueSyncer.WARNING_QUIET_PERIOD_NANOS - 1;
            syncPeak(appender, syncer, QueueSyncer.ROUNDS_BEHIND + 1);
            syncPeak(appender, syncer, QueueSyncer.ROUNDS_BEHIND + 1);
            assertEquals(2, warnings.size(), "within the quiet period");
            nanos++;
            syncPeak(appender, syncer, QueueSyncer.ROUNDS_BEHIND + 1);
            assertEquals(List.of(FALLS_BEHIND, CAUGHT_UP,
                    FALLS_BEHIND + " (fell behind 2 more times since the last warning)", CAUGHT_UP), warnings);
            nanos += QueueSyncer.WARNING_QUIET_PERIOD_NANOS;
            syncPeak(appender, syncer, QueueSyncer.ROUNDS_BEHIND + 1);
            assertEquals(List.of(FALLS_BEHIND, CAUGHT_UP), warnings.subList(4, 6), "count reset");
            nanos += QueueSyncer.WARNING_QUIET_PERIOD_NANOS;
            syncPeak(appender, syncer, QueueSyncer.ROUNDS_BEHIND);
            assertEquals(6, warnings.size(), "3 capped rounds are no episode");
        }
    }

    @Test
    void warnsOfEpisodeStartedWithinQuietPeriodAfterItIfStillBehind() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender appender = queue.createAppender();
             final QueueSyncer syncer = syncer(0)) {
            syncPeak(appender, syncer, QueueSyncer.ROUNDS_BEHIND + 1);
            assertEquals(List.of(FALLS_BEHIND, CAUGHT_UP), warnings);
            nanos += QueueSyncer.WARNING_QUIET_PERIOD_NANOS - 1;
            for (int i = 0; i < 3 * QueueSyncer.ROUNDS_BEHIND; i++) {
                appender.append(new byte[8]);
            }
            for (int round = 0; round < 2 * QueueSyncer.ROUNDS_BEHIND; round++) {
                assertTrue(syncer.sync());
            }
            assertEquals(2, warnings.size(), "within the quiet period");
            nanos++;
            assertTrue(syncer.sync());
            assertEquals(List.of(FALLS_BEHIND, CAUGHT_UP, FALLS_BEHIND), warnings, "still behind");
            while (syncer.sync()) {
                //catching up
            }
            assertEquals(List.of(FALLS_BEHIND, CAUGHT_UP, FALLS_BEHIND, CAUGHT_UP), warnings);
        }
    }

    /** Appends entries and syncs them in rounds of one entry each, as the runtime does with round limit 0 */
    private static void syncPeak(final Appender appender, final QueueSyncer syncer, final int entries) {
        for (int i = 0; i < entries; i++) {
            appender.append(new byte[8]);
        }
        while (syncer.sync()) {
            //catching up
        }
    }

    @Test
    void roundSyncsAtLeastOneEntry() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender appender = queue.createAppender();
             final QueueSyncer syncer = syncer(0)) {
            appender.append(new byte[8]);
            appender.append(new byte[8]);
            assertTrue(syncer.sync());
            assertEquals(0, syncer.durableIndex());
            assertFalse(syncer.sync());
            assertEquals(1, syncer.durableIndex());
        }
    }

    @Test
    void severalSyncersRaiseDurableIndexMonotonically() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender appender = queue.createAppender();
             final QueueSyncer first = syncer(QueueSyncer.ROUND_LIMIT);
             final QueueSyncer second = syncer(QueueSyncer.ROUND_LIMIT)) {
            for (int i = 0; i < 10; i++) {
                appender.append(new byte[8]);
            }
            assertFalse(first.sync());
            assertEquals(9, first.durableIndex());
            appender.append(new byte[8]);
            assertFalse(second.sync());
            assertEquals(10, second.durableIndex(), "starts at the persisted index of the first");
            assertEquals(10, first.durableIndex(), "visible to the first");
            assertFalse(first.sync());
            assertTrue(first.toString().endsWith("|durableIndex=10"), "adopts the persisted index of the second");
        }
    }

    @Test
    void failedFlagStopsEverySyncer() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender appender = queue.createAppender();
             final QueueSyncer syncer = syncer(QueueSyncer.ROUND_LIMIT)) {
            appender.append(new byte[8]);
            assertFalse(syncer.sync());
            assertEquals(0, syncer.durableIndex());
            try (final FixedMutableMapping syncFile = Mappings.fixedMutableMapping(new QueueFiles(dir()).syncFile(),
                    OpenMode.READ_WRITE, 0, QueueSyncFile.LENGTH)) {
                QueueSyncFile.markFailed(syncFile.buffer());
                assertTrue(QueueSyncFile.failed(syncFile.buffer()));
            }
            appender.append(new byte[8]);
            assertThrows(UncheckedIOException.class, syncer::sync);
            try (final QueueSyncer other = syncer(QueueSyncer.ROUND_LIMIT)) {
                assertThrows(UncheckedIOException.class, other::sync, "sticky");
            }
            assertEquals(0, syncer.durableIndex());
        }
    }

    @Test
    void syncFileOfInvalidLengthIsRejected() throws IOException {
        Queue.open(dir(), OpenMode.CREATE, CONFIG).close();
        try (final RandomAccessFile file = new RandomAccessFile(new QueueFiles(dir()).syncFile(), "rw")) {
            file.setLength(QueueSyncFile.LENGTH - 8);
        }
        assertThrows(IllegalStateException.class, () -> syncer(QueueSyncer.ROUND_LIMIT));
    }

    @Test
    void closedSyncerRejectsSync() {
        Queue.open(dir(), OpenMode.CREATE, CONFIG).close();
        final QueueSyncer syncer = syncer(QueueSyncer.ROUND_LIMIT);
        syncer.close();
        assertTrue(syncer.isClosed());
        assertThrows(IllegalStateException.class, syncer::sync);
    }

    @Test
    void syncRoundsAllocateNoGarbage() {
        final com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        final long[] allocated = new long[5];
        //files of 1024 regions, so that rounds cross regions but no files, since opening a rolled file allocates
        final QueueConfig config = QueueConfig.configure(CONFIG)
                .maxHeaderFileSize(1024L * REGION_SIZE)
                .maxPayloadFileSize(1024L * REGION_SIZE)
                .toImmutableQueueConfig();
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, config);
             final Appender first = queue.createAppender();
             final Appender second = queue.createAppender();
             final QueueSyncer syncer = syncer(config, QueueSyncer.ROUND_LIMIT)) {
            final byte[] data = new byte[100];
            for (int round = -3; round < allocated.length; round++) {
                for (int i = 0; i < 1000; i++) {
                    (i % 2 == 0 ? first : second).append(data);
                }
                final long before = threads.getCurrentThreadAllocatedBytes();
                syncer.sync();
                if (round >= 0) {
                    allocated[round] = threads.getCurrentThreadAllocatedBytes() - before;
                }
            }
        }
        //NOTE: tolerate sporadic bytes, e.g. objects rematerialized when the JIT deoptimizes, while allocating per
        //      round, appender or region synced would recur in every round
        assertTrue(Arrays.stream(allocated).min().orElseThrow() < 64, Arrays.toString(allocated));
    }

    private long persistedIndex() {
        try (final FixedMutableMapping syncFile = Mappings.fixedMutableMapping(new QueueFiles(dir()).syncFile(),
                OpenMode.READ_WRITE, 0, QueueSyncFile.LENGTH)) {
            return QueueSyncFile.persistedIndex(syncFile.buffer());
        }
    }
}
