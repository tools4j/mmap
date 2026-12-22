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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.tools4j.mmap.core.base.ErrorListener;
import org.tools4j.mmap.core.base.LifecycleListener;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.QueueLayoutConfig;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.BitSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit test for {@link QueueMetaFile}.
 */
class QueueMetaFileTest {

    private static final long TIMEOUT_MILLIS = 3_000;

    enum MetaFileFactory {
        MAX_IDS_256(256, QueueMetaFileTest::open),
        MAX_IDS_100(100, file -> open(file, 100));
        final int maxIds;
        private final Function<File, QueueMetaFile> factoryMethod;

        MetaFileFactory(final int maxIds, final Function<File, QueueMetaFile> factoryMethod) {
            this.maxIds = maxIds;
            this.factoryMethod = requireNonNull(factoryMethod);
        }

        QueueMetaFile openMetaFile(final File file) {
            return factoryMethod.apply(file);
        }
    }

    @ParameterizedTest(name = "factory={0}")
    @EnumSource(MetaFileFactory.class)
    void acquireAndReleaseAll(final MetaFileFactory factory) throws Exception {
        //given
        final Path tmpDir = Files.createTempDirectory(getClass().getSimpleName());
        final QueueMetaFile meta = factory.openMetaFile(metaFile(tmpDir));
        final int min = 0;
        final int cnt = factory.maxIds;

        //when + then: acquired
        assertEquals(0, meta.acquiredAppenderIdCount());

        //when + then: acquire
        for (int i = 0; i < cnt; i++) {
            assertEquals(i + min, meta.acquireAppenderId());
        }
        assertThrows(IllegalStateException.class, meta::acquireAppenderId);

        //when + then: acquired
        assertEquals(cnt, meta.acquiredAppenderIdCount());

        for (int i = 0; i < cnt; i++) {
            //when
            meta.releaseAppenderId(i + min);

            //then
            assertEquals(cnt - i - 1, meta.acquiredAppenderIdCount());
        }

        //when + then: acquired
        assertEquals(0, meta.acquiredAppenderIdCount());

        //when + then: illegal releases
        assertThrows(IllegalArgumentException.class, () -> meta.releaseAppenderId(-1));
        assertThrows(IllegalArgumentException.class, () -> meta.releaseAppenderId(factory.maxIds));
        assertThrows(IllegalArgumentException.class, () -> meta.releaseAppenderId(min - 1));

        //when
        meta.close();

        //then
        assertThrows(IllegalStateException.class, meta::acquireAppenderId);
        assertThrows(IllegalStateException.class, () -> meta.releaseAppenderId(min));
        assertEquals(0, meta.acquiredAppenderIdCount());
    }

    @ParameterizedTest(name = "factory={0}")
    @EnumSource(MetaFileFactory.class)
    void concurrentlyAcquireAndReleaseSome(final MetaFileFactory factory) throws Exception {
        final int threads = 10;
        final int repeat = 5;
        final long maxWaitMillis = 100;
        runConcurrentTest(factory, threads, repeat, maxWaitMillis);
    }

    @ParameterizedTest(name = "factory={0}")
    @EnumSource(MetaFileFactory.class)
    void concurrentlyAcquireAndReleaseMany(final MetaFileFactory factory) throws Exception {
        final int threads = factory.maxIds;
        final int repeat = 3;
        final long maxWaitMillis = 20;
        runConcurrentTest(factory, threads, repeat, maxWaitMillis);
    }

    @Test
    void instancesWithDifferentMaxIdsShareIds() throws Exception {
        //given
        final Path tmpDir = Files.createTempDirectory(getClass().getSimpleName());
        final File file = metaFile(tmpDir);
        try (final QueueMetaFile single = open(file, 1);
             final QueueMetaFile all = open(file)) {
            //then
            assertEquals(QueueMetaFormat.LENGTH, file.length(), "unchanged");

            //when + then
            assertEquals(0, single.acquireAppenderId());
            assertThrows(IllegalStateException.class, single::acquireAppenderId);
            assertThrows(IllegalArgumentException.class, () -> single.releaseAppenderId(1));
            assertEquals(1, all.acquireAppenderId());
            assertEquals(2, single.acquiredAppenderIdCount());

            //when + then
            assertTrue(all.releaseAppenderId(0));
            assertEquals(0, single.acquireAppenderId());
        }
    }

    @ParameterizedTest(name = "maxIds={0}")
    @ValueSource(ints = {1, 2, 63, 64, 65, 100, 127, 128, 129, 191, 192, 193, 200, 255, 256})
    void acquiresExactlyIdsBelowMaxIds(final int maxIds) throws Exception {
        //given
        final Path tmpDir = Files.createTempDirectory(getClass().getSimpleName());
        final File file = metaFile(tmpDir);
        try (final QueueMetaFile limited = open(file, maxIds);
             final QueueMetaFile all = open(file)) {
            //when + then
            for (int id = 0; id < maxIds; id++) {
                assertEquals(id, limited.acquireAppenderId());
            }
            assertThrows(IllegalStateException.class, limited::acquireAppenderId);
            assertThrows(IllegalArgumentException.class, () -> limited.releaseAppenderId(maxIds));

            //then: IDs from maxIds upwards remain available
            for (int id = maxIds; id < Headers.MAX_APPENDERS; id++) {
                assertEquals(id, all.acquireAppenderId());
            }
            assertThrows(IllegalStateException.class, all::acquireAppenderId);

            //when + then: released ID below maxIds is acquired again
            assertTrue(limited.releaseAppenderId(maxIds - 1));
            assertEquals(maxIds - 1, limited.acquireAppenderId());
        }
    }

    @Test
    void releasingIdNotAcquiredReturnsFalseAndCloseIsIdempotent() throws Exception {
        final Path tmpDir = Files.createTempDirectory(getClass().getSimpleName());
        final QueueMetaFile metaFile = open(metaFile(tmpDir));
        assertFalse(metaFile.releaseAppenderId(70));
        assertEquals(0, metaFile.acquireAppenderId());
        assertTrue(metaFile.releaseAppenderId(0));
        assertFalse(metaFile.releaseAppenderId(0));
        metaFile.close();
        assertTrue(metaFile.isClosed());
        metaFile.close();
        assertTrue(metaFile.isClosed());
    }

    @Test
    void releaseAllReleasesOnlyIdsBelowMaxIds() throws Exception {
        final Path tmpDir = Files.createTempDirectory(getClass().getSimpleName());
        final File file = metaFile(tmpDir);
        try (final QueueMetaFile limited = open(file, 2);
             final QueueMetaFile all = open(file)) {
            assertEquals(0, all.acquireAppenderId());
            assertEquals(1, all.acquireAppenderId());
            assertEquals(2, all.acquireAppenderId());
            assertArrayEquals(new int[] {0, 1}, limited.releaseAllAppenderIds());
            assertEquals(1, all.acquiredAppenderIdCount());
            assertArrayEquals(new int[] {2}, all.releaseAllAppenderIds());
            assertArrayEquals(new int[0], all.releaseAllAppenderIds());
        }
    }

    @Test
    void missingIncompleteOrInvalidFileIsRejected() throws Exception {
        final Path tmpDir = Files.createTempDirectory(getClass().getSimpleName());
        final File file = new File(tmpDir.toFile(), "test_meta.mmq");
        assertThrows(IllegalArgumentException.class, () -> open(file), "missing");
        try (final RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
            raf.setLength(QueueMetaFormat.LENGTH);
        }
        assertThrows(IllegalArgumentException.class, () -> open(file), "incomplete");
        try (final RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
            raf.setLength(QueueMetaFormat.LENGTH / 2);
        }
        assertThrows(IllegalArgumentException.class, () -> open(file), "incomplete and short");
        final File valid = metaFile(tmpDir);
        try (final RandomAccessFile raf = new RandomAccessFile(valid, "rw")) {
            raf.setLength(QueueMetaFormat.LENGTH - 1);
        }
        assertThrows(IllegalStateException.class, () -> open(valid), "too short");
        try (final RandomAccessFile raf = new RandomAccessFile(valid, "rw")) {
            raf.setLength(QueueMetaFormat.LENGTH + 1);
        }
        open(valid).close();//longer is valid, as on hugetlbfs, the bytes beyond ignored
    }

    @Test
    void validateMaxAppenders() {
        for (final int maxAppenders : new int[]{1, 2, 64, 100, 256}) {
            QueueValidations.validateMaxAppenders(maxAppenders);
        }
        for (final int maxAppenders : new int[]{-1, 0, 257, 512}) {
            assertThrows(IllegalArgumentException.class, () -> QueueValidations.validateMaxAppenders(maxAppenders));
        }
    }

    @Test
    void invalidMaxIds() throws Exception {
        final Path tmpDir = Files.createTempDirectory(getClass().getSimpleName());
        final File file = metaFile(tmpDir);
        assertInvalidMaxIds(file, 0);
        assertInvalidMaxIds(file, Headers.MAX_APPENDERS + 1);
    }

    private static void assertInvalidMaxIds(final File file, final int maxIds) {
        //NOTE: closes the meta file if opening unexpectedly succeeds
        assertThrows(IllegalArgumentException.class, () -> open(file, maxIds).close());
    }

    private void runConcurrentTest(final MetaFileFactory factory,
                                   final int threadCount,
                                   final int repeat,
                                   final long maxWaitMillis) throws Exception {
        //given
        final Path tmpDir = Files.createTempDirectory(getClass().getSimpleName());
        final QueueMetaFile meta = factory.openMetaFile(metaFile(tmpDir));
        final BitSet acquired = new BitSet();
        final BitSet released = new BitSet();
        final CountDownLatch latch = new CountDownLatch(threadCount);
        final Thread[] threads = initThreads(threadCount, repeat, maxWaitMillis, meta, acquired, released, latch);

        //when
        for (final Thread thread : threads) {
            thread.start();
        }
        for (final Thread thread : threads) {
            thread.join(10 * repeat * maxWaitMillis);
        }

        //then
        assertEquals(threadCount, acquired.cardinality());
        assertEquals(threadCount, released.cardinality());
        assertEquals(threadCount, acquired.length());
        assertEquals(threadCount, released.length());
        
        //when
        final int id = meta.acquireAppenderId();
        
        //then
        assertEquals(0, id);
    }

    private Thread[] initThreads(final int count,
                                 final int repeat,
                                 final long maxWaitMillis,
                                 final QueueMetaFile meta,
                                 final BitSet acquired,
                                 final BitSet released,
                                 final CountDownLatch latch) {
        requireNonNull(meta);
        requireNonNull(acquired);
        requireNonNull(released);
        requireNonNull(latch);
        final Thread[] threads = new Thread[count];
        for (int i = 0; i < count; i++) {
            final String name = "id-" + i;
            threads[i] = new Thread(null, () -> {
                for (int j = 0; j < repeat; j++) {
                    sleepRandom(maxWaitMillis);
                    final int id = meta.acquireAppenderId();
                    if (j == 0) {
                        sync(() -> acquired.set(id));
                        latch.countDown();
                        await(latch);
                    }
                    sleepRandom(maxWaitMillis);
                    meta.releaseAppenderId(id);
                    if (j == 0) {
                        sync(() -> released.set(id));
                    }
                }
            }, name);
        }
        return threads;
    }

    private static void sleepRandom(final long maxMillis) {
        sleep((long)(maxMillis * Math.random()));
    }

    private static void sleep(final long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            //ignore
        }
    }

    private static void await(final CountDownLatch latch) {
        try {
            if (!latch.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
                throw new IllegalStateException("Timed out after " + TIMEOUT_MILLIS + " ms waiting for " +
                        latch.getCount() + " threads to acquire an ID");
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting", e);
        }
    }

    private synchronized void sync(final Runnable runnable) {
        runnable.run();
    }

    /** Creates a queue with the default config in the given directory and returns its meta file */
    private static File metaFile(final Path dir) throws IOException {
        final QueueFiles files = new QueueFiles(Files.createDirectories(dir.resolve("queue")).toFile());
        QueueMetaFile.openLayout(files, OpenMode.CREATE, QueueConfig.getDefault());
        return files.metaFile();
    }

    /**
     * Opens the given meta file with all appender IDs, also while its queue is being compacted or repaired.
     *
     * @param file the meta file
     * @return the opened meta file
     */
    static QueueMetaFile open(final File file) {
        return open(file, Headers.MAX_APPENDERS);
    }

    /**
     * Opens the given meta file with the given max appender IDs, also while its queue is being compacted or repaired.
     *
     * @param file   the meta file
     * @param maxIds the max appender IDs
     * @return the opened meta file
     */
    static QueueMetaFile open(final File file, final int maxIds) {
        return QueueMetaFile.open(file, maxIds, true, LifecycleListener.NO_OP, ErrorListener.NO_OP);
    }

    /**
     * Writes the given layout to the given meta file with the given flag of a change in progress.
     *
     * @param file       the meta file
     * @param layout     the layout
     * @param changeFlag the flag of a change in progress, or null for none
     */
    static void writeLayout(final File file, final QueueLayoutConfig layout, final QueueMetaFlag changeFlag) {
        try (final QueueMetaFile metaFile = open(file)) {
            if (changeFlag == null) {
                metaFile.writeLayout(layout);
            } else {
                metaFile.writeLayout(layout, changeFlag);
            }
        }
    }
}
