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
package org.tools4j.mmap.core.internal;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.lang.management.ManagementFactory;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit test for {@link LockFile}.
 */
class LockFileTest {

    /** Short wait for a lock that is expected not to be released */
    private static final long SHORT_WAIT_MILLIS = 50;
    /** Upper bound only, for a lock that is expected to be acquired */
    private static final long MAX_WAIT_MILLIS = 10_000;

    private File lockFile;
    /** A lock file not opened before the test */
    private File newLockFile;
    private LockFile lock1;
    private LockFile lock2;
    private LockFile lock3;

    @BeforeEach
    void open(@TempDir final Path tempDir) throws IOException {
        lockFile = tempDir.resolve("test.lck").toFile();
        newLockFile = tempDir.resolve("new.lck").toFile();
        lock1 = LockFile.openReadWrite(lockFile);
        lock2 = LockFile.openReadWrite(lockFile);
        lock3 = LockFile.openReadOnly(lockFile);
    }

    @AfterEach
    void close() throws IOException {
        lock1.close();
        lock2.close();
        lock3.close();
    }

    @Test
    void acquiresFreeLockAgainOnceReleased() {
        lock1.lock();
        lock1.unlock();
        lock2.lock(false, 0);
        lock2.unlock();
    }

    @Test
    void timesOutIfLockIsHeldByAnotherLock() {
        lock1.lock();
        try {
            final IllegalStateException e = assertThrows(IllegalStateException.class,
                    () -> lock2.lock(false, SHORT_WAIT_MILLIS));
            assertTrue(e.getMessage().startsWith("Timeout after " + SHORT_WAIT_MILLIS + " ms while waiting for " +
                    "file lock"), e.getMessage());
            assertThrows(IllegalStateException.class, () -> lock2.lock(true, SHORT_WAIT_MILLIS));
            assertFalse(lock2.tryLock(SHORT_WAIT_MILLIS));
            assertFalse(lock2.tryLockShared(SHORT_WAIT_MILLIS));
        } finally {
            lock1.unlock();
        }
        assertTrue(lock2.tryLockShared(SHORT_WAIT_MILLIS));
        lock2.unlock();
    }

    @Test
    void isOpenWhileAHandleIsOpenInThisJvm() throws IOException {
        assertTrue(LockFile.isOpen(lockFile));
        assertFalse(LockFile.isOpen(newLockFile), "missing");
        try (final LockFile lock = LockFile.openReadWrite(newLockFile)) {
            assertTrue(LockFile.isOpen(newLockFile));
            assertFalse(lock.isClosed());
        }
        assertFalse(LockFile.isOpen(newLockFile), "closed");
    }

    @Test
    void syncsAreCountedForAllHandlesWhileOneIsOpen() throws IOException {
        assertEquals(0, lock2.syncCount());
        lock1.countSync();
        lock3.countSync();
        assertEquals(2, lock2.syncCount());
        try (final LockFile other = LockFile.openReadWrite(newLockFile)) {
            assertEquals(0, other.syncCount());
        }
        lock1.close();
        lock2.close();
        lock3.close();
        try (final LockFile reopened = LockFile.openReadWrite(lockFile)) {
            assertEquals(0, reopened.syncCount());
        }
    }

    @Test
    void zeroWaitTriesOnlyOnce() {
        lock1.lock();
        try {
            assertThrows(IllegalStateException.class, () -> lock2.lock(false, 0));
        } finally {
            lock1.unlock();
        }
    }

    @Test
    void sharedLocksAreHeldTogetherAndExcludeExclusiveLock() {
        lock1.lockShared();
        lock2.lock(true, 0);
        assertThrows(IllegalStateException.class, () -> lock3.lock(false, SHORT_WAIT_MILLIS));
        lock1.unlock();
        assertThrows(IllegalStateException.class, () -> lock3.lock(false, SHORT_WAIT_MILLIS));
        lock2.unlock();
        lock3.lock(false, 0);
        lock3.unlock();
    }

    @Test
    void interruptedWaitFailsWithoutWaitingForTimeout() {
        lock1.lock();
        try {
            Thread.currentThread().interrupt();
            final long start = System.nanoTime();
            final IllegalStateException e = assertThrows(IllegalStateException.class,
                    () -> lock2.lock(false, MAX_WAIT_MILLIS));
            assertTrue(Thread.interrupted(), "interrupt status kept");
            assertTrue(e.getMessage().startsWith("Interrupted while waiting for file lock"), e.getMessage());
            assertTrue(System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(MAX_WAIT_MILLIS / 2),
                    "waited for the timeout");
        } finally {
            lock1.unlock();
        }
    }

    @Test
    void acquiresLockOnceReleasedByAnotherThread() throws Exception {
        lock1.lock();
        final CountDownLatch started = new CountDownLatch(1);
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final Thread waiter = new Thread(() -> {
            started.countDown();
            try {
                lock2.lock(false, MAX_WAIT_MILLIS);
                lock2.unlock();
            } catch (final Throwable t) {
                error.set(t);
            }
        });
        waiter.start();
        assertTrue(started.await(MAX_WAIT_MILLIS, TimeUnit.MILLISECONDS));
        lock1.unlock();
        waiter.join(MAX_WAIT_MILLIS);
        assertFalse(waiter.isAlive());
        assertNull(error.get());
    }

    @Test
    void tryLockFailsWithoutWaitingWhileHeldByAnotherLock() {
        lock1.lock();
        assertFalse(lock2.tryLock());
        assertFalse(lock2.tryLockShared());
        lock1.unlock();
        assertTrue(lock2.tryLockShared());
        assertTrue(lock3.tryLockShared());
        assertFalse(lock1.tryLock(), "exclusive while shared");
        lock2.unlock();
        assertFalse(lock1.tryLock(), "exclusive while still shared by one");
        lock3.unlock();
        assertTrue(lock1.tryLock());
        lock1.unlock();
    }

    @Test
    void fileForReplacesOrAppendsEnding() {
        final File dir = new File("dir");
        assertEquals(new File(dir, "q_head.lck"), LockFile.fileFor(new File(dir, "q_head.mmq")));
        assertEquals(new File(dir, "data.lck"), LockFile.fileFor(new File(dir, "data")));
        assertEquals(new File(dir, "a.b.lck"), LockFile.fileFor(new File(dir, "a.b.c")));
        assertEquals(new File("f.lck"), LockFile.fileFor(new File("f.bin")));
        assertThrows(IllegalArgumentException.class, () -> LockFile.fileFor(new File(dir, "q.lck")));
    }

    @Test
    void concurrentClosesReleaseOnce() throws Exception {
        final Thread closer1 = new Thread(this::closeLock2);
        final Thread closer2 = new Thread(this::closeLock2);
        closer1.start();
        closer2.start();
        closer1.join(MAX_WAIT_MILLIS);
        closer2.join(MAX_WAIT_MILLIS);
        assertFalse(closer1.isAlive() || closer2.isAlive(), "closers terminated");
        assertTrue(lock2.isClosed());
        lock3.close();
        assertTrue(lock1.tryLock(), "channel still open for lock1");
        lock1.unlock();
    }

    private void closeLock2() {
        try {
            lock2.close();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Test
    void lockFailsOnceAllLocksOfFileAreClosed() throws IOException {
        final LockFile last = lock1;
        lock2.close();
        lock3.close();
        last.close();
        final IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> last.lock(false, MAX_WAIT_MILLIS));
        assertTrue(e.getMessage().startsWith("Unexpected exception"), e.getMessage());
    }

    @Test
    void locksOfDifferentFilesAreIndependent() throws IOException {
        try (final LockFile otherLock = LockFile.openReadWrite(newLockFile)) {
            lock1.lock();
            try {
                otherLock.lock(false, 0);
                otherLock.unlock();
            } finally {
                lock1.unlock();
            }
        }
    }

    @Test
    void lockAndUnlockAllocateNothing() {
        final com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();//guaranteed on HotSpot
        for (int i = 0; i < 10_000; i++) {
            lockAndUnlock();
        }
        final int cycles = 10_000;
        final long before = threads.getCurrentThreadAllocatedBytes();
        for (int i = 0; i < cycles; i++) {
            lockAndUnlock();
        }
        final long allocated = threads.getCurrentThreadAllocatedBytes() - before;
        //NOTE: tolerate sporadic bytes, e.g. objects rematerialised when the JIT deoptimizes (392 seen on Java 17),
        //      while a single allocation per cycle would amount to at least 16 bytes per cycle
        assertTrue(allocated < cycles, "allocated " + allocated + " bytes in " + cycles + " cycles");
    }

    private void lockAndUnlock() {
        lock1.lock();
        lock1.unlock();
        lock2.lockShared();
        lock3.lockShared();
        lock3.unlock();
        lock2.unlock();
    }

    @Test
    void excludesAndIsExcludedByLockOfAnotherProcessThroughJdkApi() throws Exception {
        final Process process = new ProcessBuilder(javaCommand(), "-cp", System.getProperty("java.class.path"),
                JdkLockHolder.class.getName(), lockFile.getPath()).redirectErrorStream(true).start();
        try (final BufferedReader output = new BufferedReader(new InputStreamReader(process.getInputStream(),
                StandardCharsets.UTF_8))) {
            lock1.lock();
            process.getOutputStream().write('\n');//child: try lock while we hold it
            process.getOutputStream().flush();
            assertEquals("not locked", output.readLine());
            lock1.unlock();
            process.getOutputStream().write('\n');//child: lock and hold it
            process.getOutputStream().flush();
            assertEquals("locked", output.readLine());
            assertThrows(IllegalStateException.class, () -> lock1.lock(false, SHORT_WAIT_MILLIS));
            assertThrows(IllegalStateException.class, () -> lock2.lock(true, SHORT_WAIT_MILLIS));
            assertFalse(lock1.tryLock());
            assertFalse(lock2.tryLockShared());
            process.getOutputStream().close();//child: release and exit
            assertTrue(process.waitFor(MAX_WAIT_MILLIS, TimeUnit.MILLISECONDS));
            assertEquals(0, process.exitValue(), "exit value");
            lock1.lock(false, MAX_WAIT_MILLIS);
            lock1.unlock();
        } finally {
            process.destroyForcibly();
        }
    }

    @Test
    void openReadWriteCreatesFile() throws IOException {
        assertFalse(newLockFile.exists());
        try (final LockFile lock = LockFile.openReadWrite(newLockFile)) {
            assertTrue(newLockFile.isFile());
            assertEquals(0, newLockFile.length());
            lock.lock();
            lock.unlock();
        }
    }

    @Test
    void openReadOnlyFailsForMissingFile() {
        assertThrows(IOException.class, () -> LockFile.openReadOnly(newLockFile));
    }

    @Test
    void instancesExcludeEachOther() throws IOException {
        try (final LockFile writer1 = LockFile.openReadWrite(newLockFile);
             final LockFile writer2 = LockFile.openReadWrite(newLockFile);
             final LockFile reader = LockFile.openReadOnly(newLockFile)) {
            writer1.lockShared();
            assertTrue(reader.tryLockShared());
            assertFalse(writer2.tryLock(), "exclusive while shared");
            writer1.unlock();
            reader.unlock();
            assertTrue(writer2.tryLock());
            assertFalse(writer1.tryLockShared(), "shared while exclusive");
            assertFalse(reader.tryLockShared(), "shared while exclusive");
            writer2.unlock();
        }
    }

    @Test
    void closeIsInstantAndKeepsLockOfAnotherInstance() throws Exception {
        final Process process = new ProcessBuilder(javaCommand(), "-cp", System.getProperty("java.class.path"),
                JdkLockHolder.class.getName(), newLockFile.getPath()).redirectErrorStream(true).start();
        try (final LockFile holder = LockFile.openReadWrite(newLockFile);
             final BufferedReader output = new BufferedReader(new InputStreamReader(process.getInputStream(),
                     StandardCharsets.UTF_8))) {
            holder.lockShared();
            for (int i = 0; i < 3; i++) {
                LockFile.openReadOnly(newLockFile).close();
                LockFile.openReadWrite(newLockFile).close();
                try (final LockFile other = LockFile.openReadOnly(newLockFile)) {
                    assertTrue(other.tryLockShared());
                    other.unlock();
                }
            }
            process.getOutputStream().write('\n');//child: try lock while we hold it
            process.getOutputStream().flush();
            assertEquals("not locked", output.readLine());
            holder.unlock();
            process.getOutputStream().write('\n');//child: lock and hold it
            process.getOutputStream().flush();
            assertEquals("locked", output.readLine());
            assertFalse(holder.tryLockShared());
            process.getOutputStream().close();//child: release and exit
            assertTrue(process.waitFor(MAX_WAIT_MILLIS, TimeUnit.MILLISECONDS));
            assertEquals(0, process.exitValue(), "exit value");
            assertTrue(holder.tryLock());
            holder.unlock();
        } finally {
            process.destroyForcibly();
        }
    }

    @Test
    void reopensOnceAllInstancesAreClosed() throws IOException {
        final LockFile first = LockFile.openReadWrite(newLockFile);
        final LockFile second = LockFile.openReadOnly(newLockFile);
        first.close();
        assertTrue(first.isClosed());
        assertTrue(second.tryLockShared(), "second still open");
        second.unlock();
        second.close();
        try (final LockFile reopened = LockFile.openReadWrite(newLockFile)) {
            assertTrue(reopened.tryLock());
            reopened.unlock();
        }
    }

    @Test
    void concurrentOpensAndClosesKeepLockOfAnotherInstance() throws Exception {
        final int threads = 4;
        final int rounds = 500;
        final ExecutorService executor = Executors.newFixedThreadPool(threads);
        try (final LockFile holder = LockFile.openReadWrite(newLockFile)) {
            holder.lockShared();
            final Future<?>[] futures = new Future<?>[threads];
            for (int t = 0; t < threads; t++) {
                final boolean writable = t % 2 == 0;
                futures[t] = executor.submit(() -> {
                    for (int i = 0; i < rounds; i++) {
                        try (final LockFile lock = writable ? LockFile.openReadWrite(newLockFile) :
                                LockFile.openReadOnly(newLockFile)) {
                            assertFalse(writable && lock.tryLock(), "exclusive while shared");
                            lock.lockShared();
                            lock.unlock();
                        }
                    }
                    return null;
                });
            }
            for (final Future<?> future : futures) {
                future.get(MAX_WAIT_MILLIS, TimeUnit.MILLISECONDS);
            }
            holder.unlock();
        } finally {
            executor.shutdownNow();
        }
    }

    private static String javaCommand() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    /** Locks the file through the JDK API in another process, one step per line read from standard input */
    static final class JdkLockHolder {
        @SuppressWarnings("JavaPrintToLogpoint")
        public static void main(final String... args) throws IOException {
            final BufferedReader input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            try (final RandomAccessFile raf = new RandomAccessFile(args[0], "rw")) {
                final FileChannel channel = raf.getChannel();
                input.readLine();
                final FileLock attempt = channel.tryLock();
                System.out.println(attempt == null ? "not locked" : "locked");
                if (attempt != null) {
                    attempt.release();
                }
                input.readLine();
                final FileLock lock = channel.lock();
                System.out.println("locked");
                System.out.flush();
                input.transferTo(Writer.nullWriter());//hold the lock until standard input is closed
                lock.release();
            }
        }
    }
}
