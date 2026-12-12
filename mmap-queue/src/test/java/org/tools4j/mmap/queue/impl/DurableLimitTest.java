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
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.ReaderConfig;
import org.tools4j.mmap.queue.config.SyncMode;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit test for {@link DurableLimit}, through the durable-only {@link Poller}, {@link EntryReader} and
 * {@link EntryIterator} of {@link QueueImpl}, next to readers of all entries and the {@link IndexReader}.
 */
class DurableLimitTest {
    /** Syncs on request only, so that the durable index is only raised by the test while the appender is open */
    private static final QueueConfig SYNCING_ON_REQUEST = config(SyncMode.ON, ErrorListener.NO_OP);
    private static final int ENTRIES = 5;

    @TempDir
    Path tempDir;

    private static QueueConfig config(final SyncMode syncMode, final ErrorListener errorListener) {
        return QueueConfig.configure()
                .syncMode(syncMode)
                .durabilityConfig(cfg -> cfg.syncInterval(0, TimeUnit.SECONDS))
                .lifecycleListener(LifecycleListener.NO_OP)
                .errorListener(errorListener)
                .toImmutableQueueConfig();
    }

    private File dir() {
        return tempDir.resolve("queue").toFile();
    }

    /** Makes the entries up to the given index durable, as a syncer would, through a sync file mapping of its own */
    private void makeDurable(final long index) {
        try (final QueueSyncFile syncFile = QueueSyncFile.open(new QueueFiles(dir()).syncFile(),
                AccessMode.READ_WRITE, LifecycleListener.NO_OP, ErrorListener.NO_OP)) {
            syncFile.persist(index);
            syncFile.publish(index);
        }
    }

    private static void append(final Appender appender) {
        for (int i = 0; i < ENTRIES; i++) {
            appender.append(new byte[8]);
        }
    }

    /** Polls until pending, also while the cursor moves towards a sought entry, returning the indices polled */
    private static List<Long> pollAll(final Poller poller) {
        final List<Long> indices = new ArrayList<>();
        final EntryHandler handler = (header, buffer, offset, length) -> {
            indices.add(header.index());
            return Move.NEXT;
        };
        int result;
        int polls = 0;
        while ((result = poller.poll(handler)) == Poller.ENTRY_POLLED || result == Poller.CURSOR_MOVED) {
            assertTrue(++polls <= 2 * ENTRIES + 2, "too many polls, polled: " + indices);
        }
        assertEquals(Poller.PENDING_NEXT, result);
        return indices;
    }

    private static List<Long> iterate(final Iterator<Entry> iterator) {
        final List<Long> indices = new ArrayList<>();
        while (iterator.hasNext()) {
            indices.add(iterator.next().index());
        }
        return indices;
    }

    private static long readIndex(final EntryReader reader, final long index) {
        try (final ReadingContext context = index == Index.LAST ? reader.readingLast() : reader.reading(index)) {
            return context.index();
        }
    }

    @Test
    void pollerPollsDurableEntriesOnly() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, SYNCING_ON_REQUEST);
             final Appender appender = queue.createAppender();
             final Poller durableOnly = queue.createPoller(ReaderConfig.configurePoller().durableOnly(true));
             final Poller all = queue.createPoller()) {
            append(appender);
            assertEquals(List.of(0L, 1L, 2L, 3L, 4L), pollAll(all));
            assertEquals(List.of(), pollAll(durableOnly), "nothing durable");
            makeDurable(2);
            assertEquals(List.of(0L, 1L, 2L), pollAll(durableOnly));
            makeDurable(4);
            assertEquals(List.of(3L, 4L), pollAll(durableOnly));
        }
    }

    @Test
    void pollerSeeksTheLastDurableEntry() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, SYNCING_ON_REQUEST);
             final Appender appender = queue.createAppender();
             final Poller poller = queue.createPoller(ReaderConfig.configurePoller().durableOnly(true))) {
            assertTrue(poller.durableOnly());
            append(appender);
            makeDurable(2);
            poller.seekLast();
            assertEquals(List.of(2L), pollAll(poller));
            poller.seekEnd();
            assertEquals(List.of(), pollAll(poller));
            makeDurable(3);
            assertEquals(List.of(3L), pollAll(poller));
        }
    }

    @Test
    void entryReaderReadsDurableEntriesOnly() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, SYNCING_ON_REQUEST);
             final Appender appender = queue.createAppender();
             final EntryReader reader = queue.createEntryReader(
                     ReaderConfig.configureEntryReader().durableOnly(true))) {
            assertTrue(reader.durableOnly());
            append(appender);
            assertEquals(Index.NULL, reader.lastIndex(), "nothing durable");
            assertEquals(ENTRIES - 1, reader.lastCommittedIndex());
            assertFalse(reader.hasEntry(0));
            assertEquals(Index.NULL, readIndex(reader, Index.LAST));
            makeDurable(2);
            assertEquals(2, reader.lastIndex());
            assertEquals(2, reader.durableIndex());
            assertEquals(ENTRIES - 1, reader.lastCommittedIndex());
            assertTrue(reader.hasEntry(2));
            assertFalse(reader.hasEntry(3));
            assertEquals(1, readIndex(reader, 1));
            assertEquals(Index.NULL, readIndex(reader, 3));
            assertEquals(2, readIndex(reader, Index.LAST));
            makeDurable(4);
            assertEquals(4, readIndex(reader, Index.LAST));
            assertEquals(3, readIndex(reader, 3));
        }
    }

    @Test
    void entryIteratorEndsAtTheDurableIndexOrWaitsIfContinuous() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, SYNCING_ON_REQUEST);
             final Appender appender = queue.createAppender();
             final EntryIterator iterator = queue.createEntryIterator(
                     ReaderConfig.configureEntryIterator().durableOnly(true))) {
            assertTrue(iterator.durableOnly());
            append(appender);
            makeDurable(2);
            try (final IterableContext context = iterator.readingFromFirst()) {
                assertEquals(List.of(0L, 1L, 2L), iterate(context.iterator()));
            }
            try (final IterableContext context = iterator.readingFromLast().backward()) {
                assertEquals(List.of(2L, 1L, 0L), iterate(context.iterator()));
            }
            try (final IterableContext context = iterator.readingFromEnd()) {
                assertEquals(3, context.startIndex());
            }
            try (final IterableContext context = iterator.readingFromFirst().continuous()) {
                final Iterator<Entry> entries = context.iterator();
                assertEquals(List.of(0L, 1L, 2L), iterate(entries));
                makeDurable(4);
                assertEquals(List.of(3L, 4L), iterate(entries));
            }
        }
    }

    @Test
    void readersOfAllEntriesIgnoreTheDurableIndex() {
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, SYNCING_ON_REQUEST);
             final Appender appender = queue.createAppender();
             final Poller poller = queue.createPoller();
             final EntryReader reader = queue.createEntryReader();
             final EntryIterator iterator = queue.createEntryIterator();
             final IndexReader indexReader = queue.createIndexReader()) {
            assertFalse(poller.durableOnly());
            assertFalse(reader.durableOnly());
            assertFalse(iterator.durableOnly());
            assertFalse(indexReader.durableOnly());
            append(appender);
            assertEquals(ENTRIES - 1, reader.lastIndex());
            assertEquals(ENTRIES - 1, reader.lastCommittedIndex());
            assertEquals(ENTRIES - 1, indexReader.lastIndex());
            assertEquals(ENTRIES - 1, indexReader.lastCommittedIndex());
            try (final IterableContext context = iterator.readingFromFirst()) {
                assertEquals(List.of(0L, 1L, 2L, 3L, 4L), iterate(context.iterator()));
            }
        }
    }

    @Test
    void durableOnlyReaderOfQueueThatDoesNotSyncIsRejected() {
        final QueueConfig notSyncing = config(SyncMode.OFF, ErrorListener.NO_OP);
        try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, notSyncing)) {
            assertThrows(IllegalStateException.class,
                    () -> queue.createPoller(ReaderConfig.configurePoller().durableOnly(true)));
            assertThrows(IllegalStateException.class,
                    () -> queue.createEntryReader(ReaderConfig.configureEntryReader().durableOnly(true)));
            assertThrows(IllegalStateException.class,
                    () -> queue.createEntryIterator(ReaderConfig.configureEntryIterator().durableOnly(true)));
        }
    }

    @Test
    void durableOnlyReaderOfLazyQueueFailsOnceTheQueueExistsAndDoesNotSync() {
        final List<String> errors = new ArrayList<>();
        final ErrorListener errorListener = new ErrorListener() {
            @Override
            public void onError(final Describable source, final String message, final Throwable error) {
                errors.add(error.getClass().getSimpleName());
            }
        };
        final QueueConfig notSyncing = config(SyncMode.OFF, errorListener);
        try (final Queue lazy = Queue.open(dir(), OpenMode.READ_ONLY_LAZY, notSyncing);
             final Poller poller = lazy.createPoller(ReaderConfig.configurePoller().durableOnly(true));
             final EntryReader reader = lazy.createEntryReader(ReaderConfig.configureEntryReader().durableOnly(true))) {
            assertEquals(Poller.PENDING_OPEN, poller.poll((header, buffer, offset, length) -> Move.NEXT));
            assertEquals(Index.NULL, reader.lastIndex());
            try (final Queue queue = Queue.open(dir(), OpenMode.CREATE, notSyncing);
                 final Appender appender = queue.createAppender()) {
                append(appender);
                assertEquals(Poller.UNKNOWN_ERROR, poller.poll((header, buffer, offset, length) -> Move.NEXT));
                assertEquals(List.of("IllegalStateException"), errors);
                assertThrows(IllegalStateException.class, reader::lastIndex);
            }
        }
    }
}
