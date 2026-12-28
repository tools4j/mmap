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
import org.tools4j.mmap.mapping.api.AccessMode;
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
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.tools4j.mmap.core.internal.Pages.PAGE_SIZE;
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

    /** 16 payload bytes per entry of 8 data bytes, so 3 entries per round */
    private static final long ROUND_LIMIT = 32;
    /** A page, so that entries of half a window fit the regions of a page */
    private static final long ACTIVE_WINDOW_SIZE = PAGE_SIZE;
    /** Windows active in the previous round as well synced in every second round */
    private static final int SYNC_ROUNDS = 2;
    private static final int ENTRIES_PER_ROUND = 3;
    private static final long STEP_NANOS = TimeUnit.MILLISECONDS.toNanos(100);
    /** The steps of falling behind just before warning, the first step starting to fall behind */
    private static final int STEPS_BEHIND = (int) (QueueSyncer.BEHIND_NANOS / STEP_NANOS);
    private static final String FALLS_BEHIND = "Syncing falls behind";
    private static final String LAGS_BEHIND = "Syncing lags behind";
    private static final String STALLED = "Syncing stalled";
    private static final long MAX_SYNC_ROUND_TIME_NANOS = TimeUnit.MILLISECONDS.toNanos(200);
    private static final long MAX_SYNC_LAG_NANOS = TimeUnit.SECONDS.toNanos(2);
    private static final int STEPS_TO_MAX_LAG = (int) (MAX_SYNC_LAG_NANOS / STEP_NANOS);
    /** The entries synced per second, one round per step */
    private static final int ENTRIES_PER_SECOND = (int) (ENTRIES_PER_ROUND * TimeUnit.SECONDS.toNanos(1) / STEP_NANOS);
    private static final String CAUGHT_UP = "Syncing caught up: all committed entries are synced";
    private final List<String> warnings = new ArrayList<>();
    private long nanos;
    /** The time each reading of the clock of a stalling syncer advances it, so that a round takes this long */
    private long tickNanos;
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

    private QueueSyncer laggingSyncer(final long maxSyncLagNanos) {
        return new QueueSyncer(new QueueFiles(dir()), CONFIG, SYNC_ROUNDS, maxSyncLagNanos, 0, warningRecorder,
                ROUND_LIMIT, ACTIVE_WINDOW_SIZE, () -> nanos);
    }

    private QueueSyncer stallingSyncer(final long maxSyncRoundTimeNanos) {
        return new QueueSyncer(new QueueFiles(dir()), CONFIG, SYNC_ROUNDS, 0, maxSyncRoundTimeNanos, warningRecorder,
                ROUND_LIMIT, ACTIVE_WINDOW_SIZE, () -> nanos += tickNanos);
    }

    private QueueSyncer syncer(final QueueConfig config, final long roundLimit) {
        return new QueueSyncer(new QueueFiles(dir()), config, SYNC_ROUNDS, 0, 0, warningRecorder, roundLimit,
                ACTIVE_WINDOW_SIZE, () -> nanos);
    }

    private QueueSyncer syncerOfRounds(final int activePagesSyncRounds) {
        return new QueueSyncer(new QueueFiles(dir()), CONFIG, activePagesSyncRounds, 0, 0, warningRecorder,
                QueueSyncer.ROUND_LIMIT, ACTIVE_WINDOW_SIZE, () -> nanos);
    }

    @Test
    void syncsNothingBeforeFirstEntry() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final QueueSyncer syncer = syncer(QueueSyncer.ROUND_LIMIT)) {
            assertFalse(syncer.sync(Long.MAX_VALUE));
            assertEquals(Index.NULL, syncer.durableIndex());
            try (final Appender ignored = queue.createAppender()) {
                assertFalse(syncer.sync(Long.MAX_VALUE));
                assertEquals(Index.NULL, syncer.durableIndex(), "header file, but no entry");
            }
            assertEquals(Index.NULL, syncer.durableIndex());
        }
    }

    @Test
    void syncsAllCommittedEntriesOfSeveralAppendersAcrossRolledFiles() {
        final byte[] data = new byte[1000];
        //rolls the payload files of both appenders, 4 regions each, whose size depends on the platform, by appending to
        //them rather than relying on the rolled files being mapped ahead in time
        final int rollingEntries = 2 * (int) (4L * REGION_SIZE / data.length + 1);
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender first = queue.createAppender();
             final Appender second = queue.createAppender();
             final QueueSyncer syncer = syncer(QueueSyncer.ROUND_LIMIT)) {
            for (int i = 0; i < 100; i++) {
                (i % 3 == 0 ? second : first).append(data);
            }
            assertFalse(syncer.sync(Long.MAX_VALUE));
            assertEquals(99, syncer.durableIndex());
            assertFalse(syncer.sync(Long.MAX_VALUE));
            assertEquals(99, syncer.durableIndex(), "nothing new");
            for (int i = 0; i < rollingEntries; i++) {
                (i % 2 == 0 ? second : first).append(data);
            }
            assertTrue(new File(dir(), "queue_data_0_1.mmq").exists());
            assertTrue(new File(dir(), "queue_data_1_1.mmq").exists());
            assertFalse(syncer.sync(Long.MAX_VALUE));
            assertEquals(99 + rollingEntries, syncer.durableIndex());
        }
        assertEquals(99 + rollingEntries, persistedIndex());
    }

    @Test
    void roundStopsAtRoundLimit() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender appender = queue.createAppender();
             final QueueSyncer syncer = syncer(ROUND_LIMIT)) {
            for (int i = 0; i < 20; i++) {
                appender.append(new byte[8]);
            }
            for (int round = 0; round < 6; round++) {
                assertTrue(syncer.sync(Long.MAX_VALUE));
                assertEquals(round * ENTRIES_PER_ROUND + 2, syncer.durableIndex());
            }
            assertFalse(syncer.sync(Long.MAX_VALUE));
            assertEquals(19, syncer.durableIndex());
            assertEquals(List.of(), warnings, "busy, but not appending faster than syncing");
        }
    }

    @Test
    void warnsWhenAppendingFasterThanSyncingForAWhileAndWhenCaughtUp() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender appender = queue.createAppender();
             final QueueSyncer syncer = syncer(ROUND_LIMIT)) {
            assertFalse(syncer.sync(Long.MAX_VALUE));
            //the first round of the busy period starts measuring the rates
            busy(appender, syncer, 1 + STEPS_BEHIND, ENTRIES_PER_ROUND + 1);
            assertEquals(List.of(), warnings, "just under " + QueueSyncer.BEHIND_NANOS + " ns");
            busy(appender, syncer, 1, ENTRIES_PER_ROUND + 1);
            //40 entries appended and 30 synced per second, 16 bytes each, 55 entries not synced
            assertEquals(List.of("Syncing falls behind: for 5 s, entries were appended at about 640 bytes/s and " +
                    "synced at about 480 bytes/s; 55 entries (about 880 bytes) are not synced; the disk syncs slower " +
                    "than entries are appended"), warnings);
            busy(appender, syncer, 2 * STEPS_BEHIND, ENTRIES_PER_ROUND + 1);
            assertEquals(1, warnings.size(), "warned once while behind");
            catchUp(syncer);
            assertEquals(CAUGHT_UP, warnings.get(1));
            assertEquals(2, warnings.size());
        }
    }

    @Test
    void doesNotWarnWhileBusySyncingAsFastAsAppending() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender appender = queue.createAppender();
             final QueueSyncer syncer = syncer(ROUND_LIMIT)) {
            assertFalse(syncer.sync(Long.MAX_VALUE));
            append(appender, 10);
            busy(appender, syncer, 4 * STEPS_BEHIND, ENTRIES_PER_ROUND);
            assertEquals(List.of(), warnings);
        }
    }

    @Test
    void doesNotWarnOfShortBursts() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender appender = queue.createAppender();
             final QueueSyncer syncer = syncer(ROUND_LIMIT)) {
            assertFalse(syncer.sync(Long.MAX_VALUE));
            for (int burst = 0; burst < 3; burst++) {
                busy(appender, syncer, STEPS_BEHIND / 2, 2 * ENTRIES_PER_ROUND);
                busy(appender, syncer, STEPS_BEHIND / 2, ENTRIES_PER_ROUND - 1);
            }
            assertEquals(List.of(), warnings);
        }
    }

    @Test
    void doesNotCountTheBacklogOfBeforeTheBusyPeriodAsAppendedInIt() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender appender = queue.createAppender();
             final QueueSyncer syncer = syncer(ROUND_LIMIT)) {
            assertFalse(syncer.sync(Long.MAX_VALUE));
            append(appender, 50);
            //3 s, 2 s before the backlog appended before would have counted as appending faster for 5 s
            busy(appender, syncer, 30, ENTRIES_PER_ROUND - 1);
            append(appender, 80);
            busy(appender, syncer, 30, ENTRIES_PER_ROUND - 1);
            assertEquals(List.of(), warnings, "a burst, but appending slower than syncing otherwise");
        }
    }

    @Test
    void warnsOfFallingBehindAtMostOncePerQuietPeriodCountingTheTimesNotWarned() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender appender = queue.createAppender();
             final QueueSyncer syncer = syncer(ROUND_LIMIT)) {
            assertFalse(syncer.sync(Long.MAX_VALUE));
            fallBehindAndCatchUp(appender, syncer);
            assertEquals(List.of(FALLS_BEHIND, CAUGHT_UP), kinds());
            fallBehindAndCatchUp(appender, syncer);
            fallBehindAndCatchUp(appender, syncer);
            assertEquals(2, warnings.size(), "within the quiet period");
            nanos += QueueSyncer.WARNING_QUIET_PERIOD_NANOS;
            fallBehindAndCatchUp(appender, syncer);
            assertEquals(List.of(FALLS_BEHIND, CAUGHT_UP, FALLS_BEHIND, CAUGHT_UP), kinds());
            assertTrue(warnings.get(2).endsWith(" (fell behind 2 more times since the last warning)"), warnings.get(2));
            nanos += QueueSyncer.WARNING_QUIET_PERIOD_NANOS;
            fallBehindAndCatchUp(appender, syncer);
            assertTrue(warnings.get(4).endsWith("are appended"), "count reset: " + warnings.get(4));
        }
    }

    @Test
    void warnsAfterTheQuietPeriodIfStillBehind() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender appender = queue.createAppender();
             final QueueSyncer syncer = syncer(ROUND_LIMIT)) {
            assertFalse(syncer.sync(Long.MAX_VALUE));
            fallBehindAndCatchUp(appender, syncer);
            busy(appender, syncer, STEPS_BEHIND + 1, ENTRIES_PER_ROUND + 1);
            assertEquals(2, warnings.size(), "within the quiet period");
            nanos += QueueSyncer.WARNING_QUIET_PERIOD_NANOS;
            busy(appender, syncer, 1, ENTRIES_PER_ROUND + 1);
            assertEquals(List.of(FALLS_BEHIND, CAUGHT_UP, FALLS_BEHIND), kinds(), "still behind");
            catchUp(syncer);
            assertEquals(List.of(FALLS_BEHIND, CAUGHT_UP, FALLS_BEHIND, CAUGHT_UP), kinds());
        }
    }

    @Test
    void warnsWhenTheBacklogTakesLongerThanTheMaxSyncLagAndWhenCaughtUp() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender appender = queue.createAppender();
             final QueueSyncer syncer = laggingSyncer(MAX_SYNC_LAG_NANOS)) {
            assertFalse(syncer.sync(Long.MAX_VALUE));
            append(appender, 3 * ENTRIES_PER_SECOND);
            busy(appender, syncer, STEPS_TO_MAX_LAG + 1, 0);
            assertEquals(List.of(), warnings, "not longer than the max sync lag");
            busy(appender, syncer, 1, 0);
            //90 entries of 16 bytes, 30 synced per second
            assertEquals(List.of("Syncing lags behind: the backlog of 2 s ago, 90 entries (about 1440 bytes), is not synced yet; " +
                    "at about 480 bytes/s it takes about 3 s, longer than the max sync lag of 2 s; the disk syncs the " +
                    "appended entries too slowly"), warnings);
            busy(appender, syncer, ENTRIES_PER_SECOND / ENTRIES_PER_ROUND - STEPS_TO_MAX_LAG - 3, 0);
            assertEquals(1, warnings.size(), "warned once per batch");
            catchUp(syncer);
            assertEquals(List.of(LAGS_BEHIND, CAUGHT_UP), kinds());
        }
    }

    @Test
    void doesNotWarnOfABacklogSyncedWithinTheMaxSyncLag() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender appender = queue.createAppender();
             final QueueSyncer syncer = laggingSyncer(MAX_SYNC_LAG_NANOS)) {
            assertFalse(syncer.sync(Long.MAX_VALUE));
            append(appender, 2 * ENTRIES_PER_SECOND + ENTRIES_PER_ROUND);
            catchUp(syncer);
            assertEquals(List.of(), warnings, "synced in the round at the max sync lag");
        }
    }

    @Test
    void warnsOfABacklogSyncedInTheRoundAfterTheMaxSyncLag() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender appender = queue.createAppender();
             final QueueSyncer syncer = laggingSyncer(MAX_SYNC_LAG_NANOS)) {
            assertFalse(syncer.sync(Long.MAX_VALUE));
            append(appender, 2 * ENTRIES_PER_SECOND + 2 * ENTRIES_PER_ROUND);
            catchUp(syncer);
            assertEquals(List.of(LAGS_BEHIND, CAUGHT_UP), kinds(), "checked in the round ending the busy period");
        }
    }

    @Test
    void measuresEachBatchOfABusyPeriod() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender appender = queue.createAppender();
             final QueueSyncer syncer = laggingSyncer(MAX_SYNC_LAG_NANOS)) {
            assertFalse(syncer.sync(Long.MAX_VALUE));
            append(appender, 50);
            busy(appender, syncer, 2 * STEPS_TO_MAX_LAG, ENTRIES_PER_ROUND - 1);
            assertEquals(List.of(), warnings, "busy, but each batch synced within the max sync lag");
            append(appender, 3 * ENTRIES_PER_SECOND);
            busy(appender, syncer, 2 * STEPS_TO_MAX_LAG, ENTRIES_PER_ROUND - 1);
            assertEquals(List.of(LAGS_BEHIND), kinds(), "the batch after the burst");
        }
    }

    @Test
    void warnsOfLaggingBehindAtMostOncePerQuietPeriodCountingTheTimesNotWarned() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender appender = queue.createAppender();
             final QueueSyncer syncer = laggingSyncer(MAX_SYNC_LAG_NANOS)) {
            assertFalse(syncer.sync(Long.MAX_VALUE));
            lagBehindAndCatchUp(appender, syncer);
            lagBehindAndCatchUp(appender, syncer);
            assertEquals(List.of(LAGS_BEHIND, CAUGHT_UP), kinds(), "within the quiet period");
            nanos += QueueSyncer.WARNING_QUIET_PERIOD_NANOS;
            lagBehindAndCatchUp(appender, syncer);
            assertEquals(List.of(LAGS_BEHIND, CAUGHT_UP, LAGS_BEHIND, CAUGHT_UP), kinds());
            assertTrue(warnings.get(2).endsWith(" (lagged behind 1 more time since the last warning)"),
                    warnings.get(2));
        }
    }

    @Test
    void doesNotWarnOfLaggingBehindWithoutMaxSyncLag() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender appender = queue.createAppender();
             final QueueSyncer syncer = laggingSyncer(0)) {
            assertFalse(syncer.sync(Long.MAX_VALUE));
            lagBehindAndCatchUp(appender, syncer);
            assertEquals(List.of(), warnings);
        }
    }

    /** Appends a backlog taking 3 s to sync, longer than the max sync lag, and syncs it */
    private void lagBehindAndCatchUp(final Appender appender, final QueueSyncer syncer) {
        append(appender, 3 * ENTRIES_PER_SECOND);
        catchUp(syncer);
    }

    private static void append(final Appender appender, final int entries) {
        for (int i = 0; i < entries; i++) {
            appender.append(new byte[8]);
        }
    }

    /** Falls behind for just long enough to be warned of, then catches up */
    private void fallBehindAndCatchUp(final Appender appender, final QueueSyncer syncer) {
        busy(appender, syncer, STEPS_BEHIND + 1, ENTRIES_PER_ROUND + 1);
        catchUp(syncer);
    }

    /** Runs the given number of steps, each appending the given number of entries and running one capped round */
    private void busy(final Appender appender, final QueueSyncer syncer, final int steps, final int entriesPerStep) {
        for (int step = 0; step < steps; step++) {
            nanos += STEP_NANOS;
            for (int i = 0; i < entriesPerStep; i++) {
                appender.append(new byte[8]);
            }
            assertTrue(syncer.sync(Long.MAX_VALUE), "capped");
        }
    }

    /** Runs rounds without appending until a round is no longer capped */
    private void catchUp(final QueueSyncer syncer) {
        do {
            nanos += STEP_NANOS;
        } while (syncer.sync(Long.MAX_VALUE));
    }

    /** Returns the warnings without the details of falling behind */
    private List<String> kinds() {
        return warnings.stream().map(warning -> warning.startsWith(FALLS_BEHIND) ? FALLS_BEHIND :
                warning.startsWith(LAGS_BEHIND) ? LAGS_BEHIND :
                        warning.startsWith(STALLED) ? STALLED : warning).toList();
    }

    @Test
    void warnsWhenARoundTakesLongerThanTheMaxSyncRoundTimeAndWhenCaughtUp() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender appender = queue.createAppender();
             final QueueSyncer syncer = stallingSyncer(MAX_SYNC_ROUND_TIME_NANOS)) {
            append(appender, 2);
            tickNanos = MAX_SYNC_ROUND_TIME_NANOS;
            assertFalse(syncer.sync(Long.MAX_VALUE));
            assertEquals(List.of(), warnings, "not longer than the max sync round time");
            append(appender, 2);
            tickNanos = TimeUnit.MILLISECONDS.toNanos(300);
            assertFalse(syncer.sync(Long.MAX_VALUE));
            //2 entries of 16 bytes
            assertEquals(List.of("Syncing stalled: a sync round of 2 entries (about 32 bytes) took 300 ms, longer " +
                    "than the max sync round time of 200 ms; the disk or file system stalled or syncs slowly"),
                    warnings);
            append(appender, 1);
            tickNanos = 0;
            assertFalse(syncer.sync(Long.MAX_VALUE));
            assertEquals(List.of(STALLED, CAUGHT_UP), kinds());
        }
    }

    @Test
    void warnsOfStalledRoundsAtMostOncePerQuietPeriodCountingTheTimesNotWarned() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender appender = queue.createAppender();
             final QueueSyncer syncer = stallingSyncer(MAX_SYNC_ROUND_TIME_NANOS)) {
            stallAndRecover(appender, syncer);
            stallAndRecover(appender, syncer);
            assertEquals(List.of(STALLED, CAUGHT_UP), kinds(), "not warned within the quiet period");
            nanos += QueueSyncer.WARNING_QUIET_PERIOD_NANOS;
            stallAndRecover(appender, syncer);
            assertEquals(List.of(STALLED, CAUGHT_UP, STALLED, CAUGHT_UP), kinds());
            assertEquals("Syncing stalled: a sync round of 1 entry took 1 s, longer than the max sync round time of " +
                    "200 ms; the disk or file system stalled or syncs slowly (stalled 1 more time since the last " +
                    "warning)", warnings.get(2), "without bytes per entry, unknown in rounds of one entry");
        }
    }

    @Test
    void doesNotWarnOfStalledRoundsWithoutMaxSyncRoundTime() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender appender = queue.createAppender();
             final QueueSyncer syncer = stallingSyncer(0)) {
            stallAndRecover(appender, syncer);
            assertEquals(List.of(), warnings);
        }
    }

    /** Syncs a round taking 1 s, longer than the max sync round time, then one taking no time */
    private void stallAndRecover(final Appender appender, final QueueSyncer syncer) {
        append(appender, 1);
        tickNanos = TimeUnit.SECONDS.toNanos(1);
        assertFalse(syncer.sync(Long.MAX_VALUE));
        append(appender, 1);
        tickNanos = 0;
        assertFalse(syncer.sync(Long.MAX_VALUE));
    }

    @Test
    void roundSyncsAtLeastOneEntry() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender appender = queue.createAppender();
             final QueueSyncer syncer = syncer(0)) {
            appender.append(new byte[8]);
            appender.append(new byte[8]);
            assertTrue(syncer.sync(Long.MAX_VALUE));
            assertEquals(0, syncer.durableIndex());
            assertFalse(syncer.sync(Long.MAX_VALUE));
            assertEquals(1, syncer.durableIndex());
        }
    }

    @Test
    void defersWindowsActiveInThePreviousRoundInEverySecondRound() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender appender = queue.createAppender();
             final QueueSyncer syncer = syncer(QueueSyncer.ROUND_LIMIT)) {
            append(appender, 3);
            assertFalse(syncer.sync(Index.NULL));
            assertEquals(Index.NULL, syncer.durableIndex(), "payload and header windows deferred");
            assertFalse(syncer.sync(Index.NULL));
            assertEquals(2, syncer.durableIndex(), "active in the previous round");
            append(appender, 1);
            assertFalse(syncer.sync(Index.NULL));
            assertEquals(2, syncer.durableIndex(), "deferred again");
            assertFalse(syncer.sync(Index.NULL));
            assertEquals(3, syncer.durableIndex());
        }
        assertEquals(3, persistedIndex());
    }

    @Test
    void syncsWindowsActiveInThePreviousRoundInEveryGivenNumberOfRounds() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender appender = queue.createAppender();
             final QueueSyncer syncer = syncerOfRounds(4)) {
            append(appender, 3);
            for (int round = 1; round < 4; round++) {
                assertFalse(syncer.sync(Index.NULL));
                assertEquals(Index.NULL, syncer.durableIndex(), "deferred in round " + round);
            }
            assertFalse(syncer.sync(Index.NULL));
            assertEquals(2, syncer.durableIndex(), "synced in the fourth round");
            append(appender, 1);
            for (int round = 5; round < 8; round++) {
                assertFalse(syncer.sync(Index.NULL));
                assertEquals(2, syncer.durableIndex(), "deferred in round " + round);
            }
            assertFalse(syncer.sync(Index.NULL));
            assertEquals(3, syncer.durableIndex(), "synced in the eighth round");
        }
    }

    @Test
    void syncsWindowsActiveInThePreviousRoundInEveryRoundWithOneSyncRound() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender appender = queue.createAppender();
             final QueueSyncer syncer = syncerOfRounds(1)) {
            append(appender, 3);
            assertFalse(syncer.sync(Index.NULL));
            assertEquals(Index.NULL, syncer.durableIndex(), "newly active windows deferred");
            assertFalse(syncer.sync(Index.NULL));
            assertEquals(2, syncer.durableIndex(), "synced in the next round");
        }
    }

    @Test
    void syncsActiveWindowsOfARequestedEntry() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender appender = queue.createAppender();
             final QueueSyncer syncer = syncer(QueueSyncer.ROUND_LIMIT)) {
            append(appender, 3);
            assertFalse(syncer.sync(1));
            assertEquals(2, syncer.durableIndex());
        }
    }

    @Test
    void durableIndexStopsBeforeTheEntryReachingIntoTheActiveWindow() {
        //entries of half a window and 8 bytes, the second and fourth reaching into the next window
        final byte[] data = new byte[(int) ACTIVE_WINDOW_SIZE / 2];
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender appender = queue.createAppender();
             final QueueSyncer syncer = syncer(QueueSyncer.ROUND_LIMIT)) {
            for (int i = 0; i < 3; i++) {
                appender.append(data);
            }
            assertFalse(syncer.sync(Index.NULL));
            assertEquals(Index.NULL, syncer.durableIndex(), "payload and header windows deferred");
            appender.append(data);
            appender.append(data);
            assertFalse(syncer.sync(2));
            assertEquals(2, syncer.durableIndex(),
                    "header window synced, new payload window deferred, as is no requested entry");
            assertFalse(syncer.sync(Index.NULL));
            assertEquals(2, syncer.durableIndex(), "windows active in the previous round deferred");
            assertFalse(syncer.sync(Index.NULL));
            assertEquals(4, syncer.durableIndex());
        }
    }

    @Test
    void defersTheWholeActiveWindowOfSeveralPages() {
        //entries of half a page and 8 bytes, the eighth (index 7) reaching into the second window of 4 pages
        final byte[] data = new byte[PAGE_SIZE / 2];
        final QueueConfig config = QueueConfig.configure(CONFIG)
                .maxPayloadFileSize(16L * REGION_SIZE)
                .toImmutableQueueConfig();
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, config);
             final Appender appender = queue.createAppender();
             final QueueSyncer syncer = new QueueSyncer(new QueueFiles(dir()), config, SYNC_ROUNDS, 0, 0,
                     warningRecorder, QueueSyncer.ROUND_LIMIT, 4L * PAGE_SIZE, () -> nanos)) {
            for (int i = 0; i < 3; i++) {
                appender.append(data);
            }
            assertFalse(syncer.sync(Index.NULL));
            assertEquals(Index.NULL, syncer.durableIndex(), "payload and header windows deferred");
            for (int i = 0; i < 8; i++) {
                appender.append(data);
            }
            assertFalse(syncer.sync(Index.NULL));
            assertEquals(6, syncer.durableIndex(), "stops before the window, not the page of the last entry");
            assertFalse(syncer.sync(Index.NULL));
            assertFalse(syncer.sync(Index.NULL));
            assertEquals(10, syncer.durableIndex());
        }
    }

    @Test
    void defersTheActiveWindowOfEachAppender() {
        final byte[] data = new byte[(int) ACTIVE_WINDOW_SIZE / 2];
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender first = queue.createAppender();
             final Appender second = queue.createAppender();
             final QueueSyncer syncer = syncer(QueueSyncer.ROUND_LIMIT)) {
            first.append(data);
            second.append(new byte[8]);
            assertFalse(syncer.sync(Index.NULL));
            assertEquals(Index.NULL, syncer.durableIndex());
            first.append(data);
            first.append(data);
            assertFalse(syncer.sync(Index.NULL));
            assertEquals(1, syncer.durableIndex(), "the second appender's window synced, the first's new one deferred");
            assertFalse(syncer.sync(Index.NULL));
            assertFalse(syncer.sync(Index.NULL));
            assertEquals(3, syncer.durableIndex());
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
            assertFalse(first.sync(Long.MAX_VALUE));
            assertEquals(9, first.durableIndex());
            appender.append(new byte[8]);
            assertFalse(second.sync(Long.MAX_VALUE));
            assertEquals(10, second.durableIndex(), "starts at the persisted index of the first");
            assertEquals(10, first.durableIndex(), "visible to the first");
            assertFalse(first.sync(Long.MAX_VALUE));
            assertTrue(first.toString().endsWith("|durableIndex=10"), "adopts the persisted index of the second");
        }
    }

    @Test
    void failedFlagStopsEverySyncer() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, CONFIG);
             final Appender appender = queue.createAppender();
             final QueueSyncer syncer = syncer(QueueSyncer.ROUND_LIMIT)) {
            appender.append(new byte[8]);
            assertFalse(syncer.sync(Long.MAX_VALUE));
            assertEquals(0, syncer.durableIndex());
            try (final QueueSyncFile syncFile = QueueSyncFile.open(new QueueFiles(dir()).syncFile(),
                    AccessMode.READ_WRITE, LifecycleListener.NO_OP, ErrorListener.NO_OP)) {
                syncFile.markFailed();
                assertTrue(syncFile.failed());
            }
            appender.append(new byte[8]);
            assertThrows(UncheckedIOException.class, () -> syncer.sync(Long.MAX_VALUE));
            try (final QueueSyncer other = syncer(QueueSyncer.ROUND_LIMIT)) {
                assertThrows(UncheckedIOException.class, () -> other.sync(Long.MAX_VALUE), "sticky");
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
        assertThrows(IllegalStateException.class, () -> syncer.sync(Long.MAX_VALUE));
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
                syncer.sync(Long.MAX_VALUE);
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
        try (final QueueSyncFile syncFile = QueueSyncFile.open(new QueueFiles(dir()).syncFile(),
                AccessMode.READ_ONLY, LifecycleListener.NO_OP, ErrorListener.NO_OP)) {
            return syncFile.persistedIndex();
        }
    }
}
