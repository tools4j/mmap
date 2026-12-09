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
import org.tools4j.mmap.mapping.api.FixedMutableMapping;
import org.tools4j.mmap.mapping.api.Mappings;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.queue.api.Durability;
import org.tools4j.mmap.queue.api.Index;
import org.tools4j.mmap.queue.api.Queue;
import org.tools4j.mmap.queue.api.SyncState;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.SyncMode;

import java.io.File;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit test for {@link Durability} and {@link DurabilityImpl}.
 */
class DurabilityTest {
    private static final QueueConfig SYNCING = config(SyncMode.ON);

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

    private File dir() {
        return tempDir.resolve("queue").toFile();
    }

    /** Changes the sync file as a syncer would, through a mapping of its own */
    private void changeSyncFile(final Consumer<FixedMutableMapping> change) {
        try (final FixedMutableMapping syncFile = Mappings.fixedMutableMapping(new QueueFiles(dir()).syncFile(),
                OpenMode.READ_WRITE, 0, QueueSyncFile.LENGTH)) {
            change.accept(syncFile);
        }
    }

    private void makeDurable(final long index) {
        changeSyncFile(syncFile -> {
            QueueSyncFile.persist(syncFile.buffer(), index);
            QueueSyncFile.publish(syncFile.buffer(), index);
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
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, SYNCING)) {
            final DurabilityImpl durability = (DurabilityImpl) queue.durability();//safe: QueueImpl's durability
            assertEquals(Index.NULL, durability.requestedIndex());
            makeDurable(1);
            assertEquals(1, durability.requestSync(5));
            assertEquals(1, durability.requestSync(3));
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
            final Thread failing = new Thread(() -> changeSyncFile(syncFile -> QueueSyncFile.markFailed(syncFile.buffer())));
            failing.start();
            final long start = System.nanoTime();
            assertThrows(UncheckedIOException.class, () -> durability.sync(0, 10, TimeUnit.SECONDS));
            assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(10), "not waiting for the timeout");
            failing.join();
            assertEquals(SyncState.FAILED, durability.syncState());
            assertThrows(UncheckedIOException.class, () -> durability.requestSync(0));
        }
        try (final Queue reopened = Queue.open(dir(), OpenMode.READ_WRITE, SYNCING)) {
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
}
