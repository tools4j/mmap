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
import org.tools4j.mmap.core.base.NanoClock;
import org.tools4j.mmap.core.idle.Idler;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.AsyncRuntime;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.queue.api.Appender;
import org.tools4j.mmap.queue.api.Durability;
import org.tools4j.mmap.queue.api.DurabilityStatus;
import org.tools4j.mmap.queue.api.EntryIterator;
import org.tools4j.mmap.queue.api.EntryReader;
import org.tools4j.mmap.queue.api.Index;
import org.tools4j.mmap.queue.api.IndexReader;
import org.tools4j.mmap.queue.api.Poller;
import org.tools4j.mmap.queue.api.Queue;
import org.tools4j.mmap.queue.api.SyncState;
import org.tools4j.mmap.queue.config.DurabilityConfigurator;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.SyncMode;

import java.io.File;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.tools4j.mmap.core.internal.Pages.PAGE_SIZE;

/**
 * Unit test for {@link Durability}, {@link DurabilityStatus} and {@link DurabilityImpl}.
 */
class DurabilityTest {
    private static final QueueConfig SYNCING = config(SyncMode.ON);
    private static final QueueConfig SYNCING_ON_REQUEST = config(cfg -> cfg.syncInterval(0, TimeUnit.SECONDS),
            ErrorListener.NO_OP);
    private static final byte[] ENTRY = new byte[100];

    @TempDir
    Path tempDir;

    private static QueueConfig config(final SyncMode syncMode) {
        return QueueConfig.configure()
                .syncMode(syncMode)
                .durabilityConfig(cfg -> cfg.syncInterval(5, TimeUnit.MILLISECONDS))
                .lifecycleListener(LifecycleListener.NO_OP)
                .errorListener(ErrorListener.NO_OP)
                .toImmutableQueueConfig();
    }

    private static QueueConfig config(final Consumer<DurabilityConfigurator> durabilityConfig,
                                      final ErrorListener errorListener) {
        return QueueConfig.configure()
                .syncMode(SyncMode.ON)
                .durabilityConfig(durabilityConfig)
                .lifecycleListener(LifecycleListener.NO_OP)
                .errorListener(errorListener)
                .toImmutableQueueConfig();
    }

    private static long append(final Appender appender, final int entries) {
        long last = Index.NULL;
        for (int i = 0; i < entries; i++) {
            last = appender.append(ENTRY);
        }
        return last;
    }

    /** Polls the durable index until it reaches the given index, about every 50 ms up to 10 seconds */
    private static void awaitDurable(final DurabilityStatus durability, final long index) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (durability.durableIndex() < index && System.nanoTime() < deadline) {
            //noinspection BusyWait
            Thread.sleep(50);
        }
        assertEquals(index, durability.durableIndex());
    }

    /** Polls until the runtime stopped, about every 50 ms up to 10 seconds */
    private static void awaitStopped(final AsyncRuntime runtime) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (runtime.isRunning() && System.nanoTime() < deadline) {
            //noinspection BusyWait
            Thread.sleep(50);
        }
        assertFalse(runtime.isRunning());
    }

    private long durableIndexAfterClose() {
        try (final Queue reopened = Queue.open(dir(), OpenMode.READ_ONLY, SYNCING)) {
            return reopened.durability().durableIndex();
        }
    }

    private File dir() {
        return tempDir.resolve("queue").toFile();
    }

    /** Changes the sync file as a syncer would, through a mapping of its own */
    private void changeSyncFile(final Consumer<QueueSyncFile> change) {
        try (final QueueSyncFile syncFile = QueueSyncFile.open(new QueueFiles(dir()).syncFile(),
                AccessMode.READ_WRITE, LifecycleListener.NO_OP, ErrorListener.NO_OP)) {
            change.accept(syncFile);
        }
    }

    private void makeDurable(final long index) {
        changeSyncFile(syncFile -> {
            syncFile.persist(index);
            syncFile.publish(index);
        });
    }

    @Test
    void queueThatSyncsStartsWithNothingDurable() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, SYNCING)) {
            final Durability durability = queue.durability();
            assertSame(durability, queue.durability());
            assertEquals(SyncState.OK, durability.syncState());
            assertEquals(Index.NULL, durability.durableIndex());
            assertEquals(TimeUnit.MILLISECONDS.toNanos(5), durability.syncIntervalNanos());
            makeDurable(3);
            assertEquals(3, durability.durableIndex());
        }
    }

    @Test
    void queueThatDoesNotSyncRejectsRequests() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, config(SyncMode.OFF))) {
            final Durability durability = queue.durability();
            assertEquals(SyncState.OFF, durability.syncState());
            assertEquals(Index.NULL, durability.durableIndex());
            assertThrows(IllegalStateException.class, () -> durability.requestSync(0));
            assertThrows(IllegalStateException.class, () -> durability.sync(0, 1, TimeUnit.SECONDS));
        }
    }

    @Test
    void readOnlyQueueReadsStateButRejectsRequests() {
        try (final Queue ignored = Queue.open(dir(), OpenMode.CREATE, SYNCING)) {
            makeDurable(7);
        }
        try (final Queue queue = Queue.open(dir(), OpenMode.READ_ONLY, SYNCING)) {
            final Durability durability = queue.durability();
            assertEquals(SyncState.OK, durability.syncState());
            assertEquals(7, durability.durableIndex());
            assertThrows(IllegalStateException.class, () -> durability.requestSync(8));
            assertThrows(IllegalStateException.class, () -> durability.sync(8, 1, TimeUnit.SECONDS));
        }
    }

    @Test
    void lazyQueueIsOffUntilItExists() {
        try (final Queue lazy = Queue.open(dir(), OpenMode.READ_ONLY_LAZY, SYNCING)) {
            final Durability durability = lazy.durability();
            assertEquals(SyncState.OFF, durability.syncState());
            assertEquals(Index.NULL, durability.durableIndex());
            try (final Queue ignored = Queue.open(dir(), OpenMode.CREATE, SYNCING)) {
                makeDurable(2);
                assertEquals(SyncState.OK, durability.syncState());
                assertEquals(2, durability.durableIndex());
            }
        }
    }

    @Test
    void requestRaisesRequestedIndexToTheHighestOfAllRequests() throws InterruptedException {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, SYNCING_ON_REQUEST);
             final Appender appender = queue.createAppender()) {
            final DurabilityImpl durability = (DurabilityImpl) queue.durability();//safe: QueueImpl's durability
            assertEquals(Index.NULL, durability.requestedIndex());
            append(appender, 1000);//committed, so that the syncer does not lower the requests
            makeDurable(1);
            assertEquals(1, durability.requestSync(5));
            assertTrue(durability.requestSync(3) >= 1);
            assertEquals(5, durability.requestedIndex());
            final Thread[] threads = new Thread[4];
            for (int t = 0; t < threads.length; t++) {
                final int first = t;
                threads[t] = new Thread(() -> {
                    for (int i = first; i < 1000; i += threads.length) {
                        durability.requestSync(i);
                    }
                });
                threads[t].start();
            }
            for (final Thread thread : threads) {
                thread.join();
            }
            assertEquals(999, durability.requestedIndex());
        }
    }

    @Test
    void requestBeyondTheCommittedEntriesIsLoweredToTheLastOne() throws InterruptedException {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, SYNCING_ON_REQUEST);
             final Appender appender = queue.createAppender()) {
            final DurabilityImpl durability = (DurabilityImpl) queue.durability();//safe: QueueImpl's durability
            final long last = append(appender, 3);
            durability.requestSync(1000);
            awaitDurable(durability, last);
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (durability.requestedIndex() != last && System.nanoTime() < deadline) {
                //noinspection BusyWait
                Thread.sleep(50);
            }
            assertEquals(last, durability.requestedIndex());
            final long next = append(appender, 2);
            Thread.sleep(100);
            assertEquals(last, durability.durableIndex(), "appended after the request was lowered");
            assertEquals(next, durability.sync(next, 10, TimeUnit.SECONDS));
        }
    }

    @Test
    void syncOfAnIndexNotAppendedYetSyncsTheEntriesAsTheyAreAppended() throws InterruptedException {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, SYNCING_ON_REQUEST);
             final Appender appender = queue.createAppender()) {
            final Durability durability = queue.durability();
            final long last = append(appender, 3);
            assertEquals(last, durability.sync(last, 10, TimeUnit.SECONDS));
            final CountDownLatch waiting = new CountDownLatch(1);
            final Thread appending = new Thread(() -> {
                try (final Appender other = queue.createAppender()) {
                    waiting.await();
                    for (int i = 0; i < 10; i++) {
                        other.append(ENTRY);
                        Thread.sleep(5);
                    }
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            appending.start();
            waiting.countDown();
            assertEquals(last + 10, durability.sync(last + 10, 10, TimeUnit.SECONDS));
            appending.join();
        }
    }

    @Test
    void loweringARequestBeyondTheCommittedEntriesLosesNoRequestOfAnAppender() throws InterruptedException {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, SYNCING_ON_REQUEST)) {
            final Durability durability = queue.durability();
            final AtomicBoolean done = new AtomicBoolean();
            final List<Throwable> failures = new CopyOnWriteArrayList<>();
            final Thread requesting = new Thread(() -> {
                while (!done.get()) {
                    durability.requestSync(Long.MAX_VALUE);
                    Thread.onSpinWait();
                }
            });
            final Thread[] appending = new Thread[2];
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            for (int t = 0; t < appending.length; t++) {
                appending[t] = new Thread(() -> {
                    try (final Appender appender = queue.createAppender()) {
                        for (int i = 0; i < 100; i++) {
                            appender.append(ENTRY);
                            appender.requestSync();
                            while (!appender.isSynced() && System.nanoTime() < deadline) {
                                Thread.onSpinWait();
                            }
                            assertTrue(appender.isSynced(), "request of entry " + appender.lastAppendedIndex());
                        }
                    } catch (final Throwable e) {
                        failures.add(e);
                    }
                });
            }
            requesting.start();
            for (final Thread thread : appending) {
                thread.start();
            }
            for (final Thread thread : appending) {
                thread.join();
            }
            done.set(true);
            requesting.join();
            assertEquals(List.of(), failures);
        }
    }

    @Test
    void requestRaisedWhileARoundEndsIsNotLostWhenTheNextRoundDefers() throws InterruptedException {
        //NOTE: an appender requests its entry and waits for it, over and over, so that each request may be raised as a
        //      round ends, while another appends entries of a quarter page without requests, so that the rounds find
        //      new pages to defer
        final byte[] large = new byte[PAGE_SIZE / 4];
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, SYNCING_ON_REQUEST)) {
            final AtomicBoolean done = new AtomicBoolean();
            final Thread appending = new Thread(() -> {
                try (final Appender other = queue.createAppender()) {
                    while (!done.get()) {
                        other.append(large);
                        LockSupport.parkNanos(5_000);
                    }
                }
            });
            appending.start();
            final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            try (final Appender appender = queue.createAppender()) {
                for (int i = 0; i < 1000 && System.nanoTime() < end; i++) {
                    appender.append(ENTRY);
                    appender.requestSync();
                    final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (!appender.isSynced() && System.nanoTime() < deadline) {
                        Thread.onSpinWait();
                    }
                    assertTrue(appender.isSynced(), "request of entry " + appender.lastAppendedIndex());
                }
            } finally {
                done.set(true);
                appending.join();
            }
        }
    }

    @Test
    void syncReturnsOnceDurableOrWhenTimeElapsed() throws InterruptedException {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, SYNCING)) {
            final Durability durability = queue.durability();
            makeDurable(4);
            assertEquals(4, durability.sync(4, 0, TimeUnit.SECONDS), "already durable");
            assertEquals(4, durability.sync(5, 50, TimeUnit.MILLISECONDS), "time elapsed");
            final CountDownLatch waiting = new CountDownLatch(1);
            final Thread syncer = new Thread(() -> {
                try {
                    waiting.await();
                    makeDurable(9);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            syncer.start();
            waiting.countDown();
            assertEquals(9, durability.sync(8, 10, TimeUnit.SECONDS));
            syncer.join();
        }
    }

    @Test
    void failedSyncIsReportedAlsoWhileWaiting() throws InterruptedException {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, SYNCING)) {
            final Durability durability = queue.durability();
            final Thread failing = new Thread(() -> changeSyncFile(QueueSyncFile::markFailed));
            failing.start();
            final long start = System.nanoTime();
            assertThrows(UncheckedIOException.class, () -> durability.sync(0, 10, TimeUnit.SECONDS));
            assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(10), "not waiting for the timeout");
            failing.join();
            assertEquals(SyncState.FAILED, durability.syncState());
            assertThrows(UncheckedIOException.class, () -> durability.requestSync(0));
        }
        assertThrows(IllegalStateException.class, () -> Queue.open(dir(), OpenMode.READ_WRITE, SYNCING),
                "no writer until repaired");
        try (final Queue reopened = Queue.open(dir(), OpenMode.READ_ONLY, SYNCING)) {
            assertEquals(SyncState.FAILED, reopened.durability().syncState(), "sticky across reopen");
        }
    }

    @Test
    void closedQueueRejectsDurabilityCalls() {
        final Durability durability;
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, SYNCING)) {
            durability = queue.durability();
            assertEquals(SyncState.OK, durability.syncState());
        }
        assertThrows(IllegalStateException.class, durability::durableIndex);
        assertThrows(IllegalStateException.class, durability::syncState);
        assertThrows(IllegalStateException.class, () -> durability.requestSync(0));
        assertThrows(IllegalStateException.class, () -> durability.sync(0, 1, TimeUnit.SECONDS));
    }

    @Test
    void queueElementsReadTheDurabilityStatusThemselvesWhileOpen() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, SYNCING_ON_REQUEST)) {
            final Appender appender = queue.createAppender();
            final Poller poller = queue.createPoller();
            final EntryReader entryReader = queue.createEntryReader();
            final EntryIterator entryIterator = queue.createEntryIterator();
            final IndexReader indexReader = queue.createIndexReader();
            final List<DurabilityStatus> elements = List.of(appender, poller, entryReader, entryIterator, indexReader);
            for (final DurabilityStatus element : elements) {
                assertEquals(Index.NULL, element.durableIndex(), "nothing durable");
                assertEquals(SyncState.OK, element.syncState());
            }
            appender.append(new byte[8]);
            makeDurable(0);
            for (final DurabilityStatus element : elements) {
                assertEquals(0, element.durableIndex());
            }
            appender.close();
            poller.close();
            entryReader.close();
            entryIterator.close();
            indexReader.close();
            for (final DurabilityStatus element : elements) {
                assertThrows(IllegalStateException.class, element::durableIndex);
                assertThrows(IllegalStateException.class, element::syncState);
            }
        }
    }

    @Test
    void appenderSyncsTheEntriesAppendedThroughIt() throws InterruptedException {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, SYNCING_ON_REQUEST);
             final Appender appender = queue.createAppender()) {
            assertEquals(Index.NULL, appender.sync(0, TimeUnit.SECONDS), "nothing appended");
            assertTrue(appender.isSynced(), "nothing appended");
            final long last = append(appender, 10);
            assertFalse(appender.isSynced());
            assertEquals(last, appender.sync(10, TimeUnit.SECONDS));
            assertTrue(appender.isSynced());
            final long next = append(appender, 5);
            assertFalse(appender.isSynced());
            assertTrue(appender.requestSync() <= next);
            awaitDurable(appender, next);
            assertTrue(appender.isSynced());
        }
    }

    @Test
    void appenderSyncsAlsoTheEntriesOfOtherAppendersBeforeItsLast() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, SYNCING_ON_REQUEST);
             final Appender first = queue.createAppender();
             final Appender second = queue.createAppender()) {
            append(first, 3);
            final long last = append(second, 4);
            assertFalse(first.isSynced());
            assertEquals(last, second.sync(10, TimeUnit.SECONDS));
            assertTrue(first.isSynced(), "the entries of the first appender are before the last of the second");
        }
    }

    @Test
    void appenderRejectsSyncingIfClosedOrTheQueueDoesNotSync() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, config(SyncMode.OFF))) {
            final Appender appender = queue.createAppender();
            append(appender, 1);
            assertThrows(IllegalStateException.class, appender::requestSync);
            assertThrows(IllegalStateException.class, () -> appender.sync(1, TimeUnit.SECONDS));
            assertEquals(SyncState.OFF, appender.syncState());
            assertFalse(appender.isSynced(), "never synced");
            appender.close();
            assertThrows(IllegalStateException.class, appender::isSynced);
            assertThrows(IllegalStateException.class, appender::requestSync);
            assertThrows(IllegalStateException.class, () -> appender.sync(1, TimeUnit.SECONDS));
        }
    }

    @Test
    void requestedEntriesBecomeDurable() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, SYNCING_ON_REQUEST);
             final Appender appender = queue.createAppender()) {
            final long last = append(appender, 10);
            assertEquals(last, queue.durability().sync(last, 10, TimeUnit.SECONDS));
            assertEquals(last, queue.durability().durableIndex());
        }
    }

    @Test
    void entriesBecomeDurableAtTheSyncInterval() throws InterruptedException {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, SYNCING);
             final Appender appender = queue.createAppender()) {
            awaitDurable(queue.durability(), append(appender, 5));
        }
    }

    @Test
    void closingAnAppenderRequestsTheEntriesToBeSynced() throws InterruptedException {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, SYNCING_ON_REQUEST)) {
            final long last;
            try (final Appender appender = queue.createAppender()) {
                last = append(appender, 3);
            }
            awaitDurable(queue.durability(), last);
        }
    }

    @Test
    void closingTheQueueSyncsAllEntries() {
        final long last;
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, SYNCING_ON_REQUEST)) {
            last = append(queue.createAppender(), 100);//closed by the queue
        }
        assertEquals(last, durableIndexAfterClose());
    }

    @Test
    void closingTheQueueSyncsOnTheClosingThreadOnceTheRuntimeStopped() throws InterruptedException {
        final AsyncRuntime runtime = AsyncRuntime.create("test-syncer", Idler.busySpin(), false);
        final long last;
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE,
                config(cfg -> cfg.syncInterval(0, TimeUnit.SECONDS).syncerRuntime(runtime), ErrorListener.NO_OP));
             final Appender appender = queue.createAppender()) {
            final long first = append(appender, 1);
            assertEquals(first, queue.durability().sync(first, 10, TimeUnit.SECONDS));
            runtime.close();
            awaitStopped(runtime);
            last = append(appender, 10);
        }
        assertEquals(last, durableIndexAfterClose());
    }

    @Test
    void closingTheQueueGivesUpTheFinalSyncAfterTheCloseTimeout() {
        final List<String> errors = new CopyOnWriteArrayList<>();
        final ErrorListener errorListener = new ErrorListener() {
            @Override
            public void onError(final Describable source, final String message, final Throwable error) {
                errors.add(message);
            }
        };
        //a running runtime never executing the sync task
        final AsyncRuntime runtime = mock(AsyncRuntime.class);
        when(runtime.isRunning()).thenReturn(true);
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, config(cfg -> cfg
                .syncInterval(0, TimeUnit.SECONDS)
                .syncerRuntime(runtime)
                .closeTimeout(100, TimeUnit.MILLISECONDS), errorListener));
             final Appender appender = queue.createAppender()) {
            append(appender, 1);
        }
        assertEquals(List.of("Recurring task did not stop gracefully, stopping it immediately",
                "Recurring task did not stop within the timeout"), errors);
        assertEquals(Index.NULL, durableIndexAfterClose());
    }

    @Test
    void failedSyncStopsSyncingAndIsReportedOnce() throws InterruptedException {
        final AtomicInteger errors = new AtomicInteger();
        final ErrorListener errorListener = new ErrorListener() {
            @Override
            public void onError(final Describable source, final String message, final Throwable error) {
                errors.incrementAndGet();
            }
        };
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE,
                config(cfg -> cfg.syncInterval(1, TimeUnit.MILLISECONDS), errorListener))) {
            changeSyncFile(QueueSyncFile::markFailed);
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (errors.get() == 0 && System.nanoTime() < deadline) {
                //noinspection BusyWait
                Thread.sleep(50);
            }
            Thread.sleep(100);
            assertEquals(1, errors.get(), "reported once, then stopped");
            assertEquals(SyncState.FAILED, queue.durability().syncState());
        }
        assertEquals(1, errors.get(), "no final sync after the failure");
    }

    @Test
    void abortedSyncingIsReportedAndStartedAgainOnlyByStartSyncing() throws InterruptedException {
        final AtomicInteger errors = new AtomicInteger();
        final ErrorListener errorListener = new ErrorListener() {
            @Override
            public void onError(final Describable source, final String message, final Throwable error) {
                errors.incrementAndGet();
            }
        };
        final List<AsyncRuntime> runtimes = new CopyOnWriteArrayList<>();
        final Supplier<AsyncRuntime> runtimeSupplier = () -> {
            final AsyncRuntime runtime = SyncerRuntimes.newSyncerRuntime();
            runtimes.add(runtime);
            return runtime;
        };
        final AtomicBoolean failing = new AtomicBoolean();
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, SYNCING_ON_REQUEST);
             final Appender appender = queue.createAppender()) {
            final QueueConfig effective = QueueLayoutConfigs.applyLayout(SYNCING_ON_REQUEST, queue.layout());
            final Supplier<QueueConfig> config = () -> {
                if (failing.get()) {
                    throw new Error("test error aborting the syncer");
                }
                return effective;
            };
            final DurabilityImpl durability = new DurabilityImpl(new QueueFiles(dir()), AccessMode.READ_WRITE,
                    Index.NULL, DurabilityConfigurator.configure().syncInterval(0, TimeUnit.SECONDS)
                    .syncerRuntimeSupplier(runtimeSupplier), config,
                    LifecycleListener.NO_OP, errorListener, NanoClock.SYSTEM);
            try {
                assertEquals(SyncState.OK, durability.syncState());
                failing.set(true);
                final long first = append(appender, 1);
                durability.requestSync(first);
                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (durability.syncState() != SyncState.ABORTED && System.nanoTime() < deadline) {
                    //noinspection BusyWait
                    Thread.sleep(50);
                }
                assertEquals(SyncState.ABORTED, durability.syncState());
                assertEquals(1, errors.get(), "reported once");
                assertThrows(IllegalStateException.class, () -> durability.requestSync(first));
                durability.requestSyncOnAppenderClose(first);
                assertEquals(SyncState.ABORTED, durability.syncState(), "not restarted by requests");
                assertEquals(1, runtimes.size());
                awaitStopped(runtimes.get(0));

                failing.set(false);
                durability.startSyncing();
                assertEquals(SyncState.OK, durability.syncState());
                assertEquals(2, runtimes.size(), "runtime supplied again");
                final long last = append(appender, 10);
                assertEquals(last, durability.sync(last, 10, TimeUnit.SECONDS));
                durability.startSyncing();
                assertEquals(2, runtimes.size(), "no new task while running");
            } finally {
                durability.closer().close();
            }
            awaitStopped(runtimes.get(1));
        }
    }

    @Test
    void syncWaitsAtMostTheMaxWaitOnTheClock() {
        final AtomicLong nanos = new AtomicLong();
        final NanoClock minutePerReading = () -> nanos.addAndGet(TimeUnit.MINUTES.toNanos(1));
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, SYNCING_ON_REQUEST)) {
            final QueueConfig effective = QueueLayoutConfigs.applyLayout(SYNCING_ON_REQUEST, queue.layout());
            final DurabilityImpl durability = new DurabilityImpl(new QueueFiles(dir()), AccessMode.READ_WRITE,
                    Index.NULL, DurabilityConfigurator.configure(), () -> effective,
                    LifecycleListener.NO_OP, ErrorListener.NO_OP, minutePerReading);
            try {
                assertTimeoutPreemptively(Duration.ofSeconds(10), () ->
                        assertEquals(Index.NULL, durability.sync(0, 1, TimeUnit.HOURS), "nothing appended"));
                assertTrue(nanos.get() >= TimeUnit.HOURS.toNanos(1));
            } finally {
                durability.closer().close();
            }
        }
    }

    @Test
    void startSyncingStartsUpFrontAndOnlyOnce() {
        final AtomicInteger supplied = new AtomicInteger();
        final Supplier<AsyncRuntime> runtimeSupplier = () -> {
            supplied.incrementAndGet();
            return SyncerRuntimes.sharedSyncerRuntime();
        };
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE,
                config(cfg -> cfg.syncInterval(0, TimeUnit.SECONDS).syncerRuntimeSupplier(runtimeSupplier),
                        ErrorListener.NO_OP));
             final Appender appender = queue.createAppender()) {
            final Durability durability = queue.durability();
            assertEquals(0, supplied.get(), "not started on open without interval");
            durability.startSyncing();
            durability.startSyncing();
            assertEquals(1, supplied.get(), "started once");
            final long last = append(appender, 3);
            assertEquals(last, durability.sync(last, 10, TimeUnit.SECONDS));
            assertEquals(1, supplied.get(), "requests use the started task");
        }
    }

    @Test
    void startingWithStoppedRuntimeFailsAndStaysAborted() throws InterruptedException {
        final AsyncRuntime runtime = AsyncRuntime.create("test-syncer", Idler.busySpin(), false);
        runtime.close();
        awaitStopped(runtime);
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE,
                config(cfg -> cfg.syncInterval(0, TimeUnit.SECONDS).syncerRuntime(runtime), ErrorListener.NO_OP))) {
            final Durability durability = queue.durability();
            assertThrows(IllegalArgumentException.class, () -> durability.requestSync(0));
            assertEquals(SyncState.ABORTED, durability.syncState());
            assertThrows(IllegalArgumentException.class, durability::startSyncing);
            assertEquals(SyncState.ABORTED, durability.syncState());
        }
    }

    @Test
    void openFailsIfSyncingAtIntervalCannotStart() throws InterruptedException {
        final AsyncRuntime runtime = AsyncRuntime.create("test-syncer", Idler.busySpin(), false);
        runtime.close();
        awaitStopped(runtime);
        assertThrows(IllegalArgumentException.class, () -> Queue.open(dir(), OpenMode.CREATE,
                config(cfg -> cfg.syncInterval(1, TimeUnit.MILLISECONDS).syncerRuntime(runtime), ErrorListener.NO_OP)));
    }

    @Test
    void durabilityCannotBeClosedThroughCast() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, SYNCING)) {
            assertFalse(queue.durability() instanceof AutoCloseable);
        }
    }
}
