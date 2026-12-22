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
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.tools4j.mmap.core.base.ErrorListener;
import org.tools4j.mmap.core.base.LifecycleListener;
import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.queue.api.Appender;
import org.tools4j.mmap.queue.api.DurabilityStatus;
import org.tools4j.mmap.queue.api.EntryHandler;
import org.tools4j.mmap.queue.api.Move;
import org.tools4j.mmap.queue.api.Poller;
import org.tools4j.mmap.queue.api.Queue;
import org.tools4j.mmap.queue.config.AppenderConfig;
import org.tools4j.mmap.queue.config.MappingStrategy;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.ReaderConfig;
import org.tools4j.mmap.queue.config.SyncMode;

import java.io.File;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Allocation test for {@link Appender} and {@link Poller} of {@link QueueImpl}: appending and polling in steady state,
 * across header and payload regions with every mapping strategy, allocates no garbage on the appending and polling
 * thread, and neither does polling while waiting for the queue, its header file and its first entry to be created,
 * or for recovery by a writer,
 * nor reading the {@link DurabilityStatus} of the appender, requesting syncs and checking whether they are done
 * once syncing started, nor polling durable entries only, also at the durable index.
 */
class AllocationTest {
    private static final com.sun.management.ThreadMXBean THREAD_MX_BEAN =
            (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    private static final int WARMUP_ROUNDS = 3;
    private static final int MEASURED_ROUNDS = 5;
    private static final int ENTRIES_PER_ROUND = 100_000;
    private static final int PENDING_POLLS = 10_000;
    private static final int REGION_SIZE = 64 * 1024;

    @TempDir
    Path tempDir;

    private final MutableMemoryBuffer message = MemoryBuffers.allocateHeap(64);
    private long sum;
    private static final EntryHandler HANDLER_NOT_INVOKED = (index, buffer, offset, length) -> {
        throw new AssertionError("No entry expected at index " + index);
    };
    private final EntryHandler handler = (index, buffer, offset, length) -> {
        sum += buffer.getLong(offset);
        return Move.NEXT;
    };

    @ParameterizedTest(name = "{0}")
    @EnumSource(MappingStrategy.class)
    void appendAndPollAllocateNoGarbage(final MappingStrategy strategy) {
        final QueueConfig config = QueueConfig.configure()
                .headerRegionSize(REGION_SIZE)
                .payloadRegionSize(REGION_SIZE)
                .lifecycleListener(LifecycleListener.NO_OP)
                .errorListener(ErrorListener.NO_OP)
                .toImmutableQueueConfig();
        final long[] allocatedPerRound = new long[MEASURED_ROUNDS];
        try (final Queue queue = Queue.open(tempDir.resolve("queue").toFile(), OpenMode.CREATE, config);
             final Appender appender = queue.createAppender(AppenderConfig.configure().mappingStrategy(strategy));
             final Poller poller = queue.createPoller(ReaderConfig.configurePoller().mappingStrategy(strategy))) {
            for (int round = 0; round < WARMUP_ROUNDS; round++) {
                appendAndPoll(appender, poller);
            }
            for (int round = 0; round < MEASURED_ROUNDS; round++) {
                final long before = THREAD_MX_BEAN.getCurrentThreadAllocatedBytes();
                appendAndPoll(appender, poller);
                allocatedPerRound[round] = THREAD_MX_BEAN.getCurrentThreadAllocatedBytes() - before;
            }
        }
        assertThat(sum).isPositive();
        //NOTE: tolerate sporadic bytes, e.g. objects rematerialized when the JIT deoptimizes, while a single
        //      allocation per append or poll would amount to at least 16 bytes per entry
        assertThat(Arrays.stream(allocatedPerRound).max().orElseThrow())
                .as("max bytes allocated per round of %s entries, in rounds %s",
                        ENTRIES_PER_ROUND, Arrays.toString(allocatedPerRound))
                .isLessThan(ENTRIES_PER_ROUND);
        //NOTE: sporadic allocations don't recur in every round, while a single allocation per region the appender or
        //      poller moves to would amount to well over a kilobyte per round (over a hundred regions each)
        assertThat(Arrays.stream(allocatedPerRound).min().orElseThrow())
                .as("min bytes allocated per round of %s entries, crossing a region every %s bytes, in rounds %s",
                        ENTRIES_PER_ROUND, REGION_SIZE, Arrays.toString(allocatedPerRound))
                .isLessThan(1024);
    }

    static Stream<Arguments> pendingPollCases() {
        return Stream.of(MappingStrategy.values())
                .flatMap(strategy -> Stream.of(Arguments.of(strategy, false), Arguments.of(strategy, true)));
    }

    @ParameterizedTest(name = "{0}, rollHeaderFile={1}")
    @MethodSource("pendingPollCases")
    void pendingPollsAllocateNoGarbage(final MappingStrategy strategy, final boolean rollHeaderFile) {
        final QueueConfig config = QueueConfig.configure()
                .rollHeaderFile(rollHeaderFile)
                .lifecycleListener(LifecycleListener.NO_OP)
                .errorListener(ErrorListener.NO_OP)
                .toImmutableQueueConfig();
        final File file = tempDir.resolve("queue").toFile();
        try (final Queue lazyQueue = Queue.open(file, OpenMode.READ_ONLY_LAZY, config);
             final Poller poller = lazyQueue.createPoller(ReaderConfig.configurePoller().mappingStrategy(strategy))) {
            assertPendingPollsAllocateNoGarbage(poller, Poller.PENDING_OPEN, "queue does not exist");
            try (final Queue queue = Queue.open(file, OpenMode.CREATE, config)) {
                assertPendingPollsAllocateNoGarbage(poller, Poller.PENDING_OPEN, "header file does not exist");
                try (final Appender ignored = queue.createAppender()) {
                    assertPendingPollsAllocateNoGarbage(poller, Poller.PENDING_NEXT, "queue is empty");
                }
            }
        }
    }

    @Test
    void pollsWaitingForRecoveryAllocateNoGarbage() {
        final QueueConfig config = QueueConfig.configure()
                .syncMode(SyncMode.ON)
                .lifecycleListener(LifecycleListener.NO_OP)
                .errorListener(ErrorListener.NO_OP)
                .toImmutableQueueConfig();
        final File file = tempDir.resolve("queue").toFile();
        try (final Queue queue = Queue.open(file, OpenMode.CREATE, config);
             final Appender appender = queue.createAppender()) {
            appender.append(message, 0, message.capacity());
        }
        try (final QueueSyncFile syncFile = QueueSyncFile.open(new QueueFiles(file).syncFile(), AccessMode.READ_WRITE,
                LifecycleListener.NO_OP, ErrorListener.NO_OP)) {
            syncFile.startTerm(syncFile.storedIdentity());//as a writer crashing
        }
        try (final Queue queue = Queue.open(file, OpenMode.READ_ONLY, config);
             final Poller poller = queue.createPoller()) {
            assertPendingPollsAllocateNoGarbage(poller, Poller.PENDING_RECOVERY, "recovery is pending");
        }
    }

    @Test
    void durabilityStatusAndSyncRequestsAllocateNoGarbage() {
        final QueueConfig config = QueueConfig.configure()
                .syncMode(SyncMode.ON)
                .durabilityConfig(cfg -> cfg.syncInterval(0, TimeUnit.SECONDS))
                .lifecycleListener(LifecycleListener.NO_OP)
                .errorListener(ErrorListener.NO_OP)
                .toImmutableQueueConfig();
        try (final Queue queue = Queue.open(tempDir.resolve("queue").toFile(), OpenMode.CREATE, config);
             final Appender appender = queue.createAppender()) {
            appender.append(message, 0, message.capacity());
            readStatusAndRequestSyncs(appender);//starts syncing, and warms up
            final long before = THREAD_MX_BEAN.getCurrentThreadAllocatedBytes();
            final long sum = readStatusAndRequestSyncs(appender);
            final long allocated = THREAD_MX_BEAN.getCurrentThreadAllocatedBytes() - before;
            assertThat(sum).isNotNegative();
            //NOTE: tolerate sporadic allocations, while a single allocation per call would be at least 16 bytes
            assertThat(allocated)
                    .as("bytes allocated by %s calls of each", PENDING_POLLS)
                    .isLessThan(8L * PENDING_POLLS);
        }
    }

    @Test
    void durableOnlyPollsAllocateNoGarbage() {
        final QueueConfig config = QueueConfig.configure()
                .syncMode(SyncMode.ON)
                .durabilityConfig(cfg -> cfg.syncInterval(0, TimeUnit.SECONDS))
                .lifecycleListener(LifecycleListener.NO_OP)
                .errorListener(ErrorListener.NO_OP)
                .toImmutableQueueConfig();
        try (final Queue queue = Queue.open(tempDir.resolve("queue").toFile(), OpenMode.CREATE, config);
             final Appender appender = queue.createAppender();
             final Poller poller = queue.createPoller(ReaderConfig.configurePoller().durableOnly(true))) {
            appendSyncAndPollDurable(appender, poller);//warm up
            appendSyncAndPollDurable(appender, poller);//warm up
            final long allocated = appendSyncAndPollDurable(appender, poller);
            assertThat(sum).isPositive();
            //NOTE: tolerate sporadic allocations, while a single allocation per poll would be at least 16 bytes
            assertThat(allocated)
                    .as("bytes allocated by polling %s durable entries and %s times at the durable index",
                            PENDING_POLLS, PENDING_POLLS)
                    .isLessThan(8L * PENDING_POLLS);
        }
    }

    /**
     * Appends entries and makes them durable, then polls them and polls at the durable index; returns the bytes
     * allocated by the polls
     */
    private long appendSyncAndPollDurable(final Appender appender, final Poller poller) {
        for (int i = 0; i < PENDING_POLLS; i++) {
            message.putLong(0, i + 1);
            appender.append(message, 0, message.capacity());
        }
        appender.sync(10, TimeUnit.SECONDS);
        final long before = THREAD_MX_BEAN.getCurrentThreadAllocatedBytes();
        int unexpectedResults = 0;
        for (int i = 0; i < PENDING_POLLS; i++) {
            if (poller.poll(handler) != Poller.ENTRY_POLLED) {
                unexpectedResults++;
            }
        }
        unexpectedResults += pendingPolls(poller, Poller.PENDING_NEXT);
        final long allocated = THREAD_MX_BEAN.getCurrentThreadAllocatedBytes() - before;
        assertThat(unexpectedResults).as("unexpected poll results").isZero();
        return allocated;
    }

    private static long readStatusAndRequestSyncs(final Appender appender) {
        long sum = 0;
        for (int i = 0; i < PENDING_POLLS; i++) {
            sum += appender.durableIndex() + 1 + appender.syncState().ordinal() + appender.requestSync() + 1 +
                    (appender.isSynced() ? 1 : 0);
        }
        return sum;
    }

    private static void assertPendingPollsAllocateNoGarbage(final Poller poller, final int pendingResult,
                                                            final String phase) {
        pendingPolls(poller, pendingResult);//warm up
        final long before = THREAD_MX_BEAN.getCurrentThreadAllocatedBytes();
        final int unexpectedResults = pendingPolls(poller, pendingResult);
        final long allocated = THREAD_MX_BEAN.getCurrentThreadAllocatedBytes() - before;
        assertThat(unexpectedResults).as("unexpected poll results while %s", phase).isZero();
        //NOTE: tolerate sporadic allocations, e.g. objects rematerialized when the JIT deoptimizes (seen up to ~25KB),
        //      while a single allocation per poll would amount to at least 16 bytes per poll
        assertThat(allocated)
                .as("bytes allocated by %s polls while %s", PENDING_POLLS, phase)
                .isLessThan(8L * PENDING_POLLS);
    }

    private static int pendingPolls(final Poller poller, final int pendingResult) {
        int unexpectedResults = 0;
        for (int i = 0; i < PENDING_POLLS; i++) {
            if (poller.poll(HANDLER_NOT_INVOKED) != pendingResult) {
                unexpectedResults++;
            }
        }
        return unexpectedResults;
    }

    private void appendAndPoll(final Appender appender, final Poller poller) {
        for (int i = 0; i < ENTRIES_PER_ROUND; i++) {
            message.putLong(0, i);
            appender.append(message, 0, message.capacity());
            while (poller.poll(handler) != Poller.ENTRY_POLLED) {
                //poll until available
            }
        }
    }
}
