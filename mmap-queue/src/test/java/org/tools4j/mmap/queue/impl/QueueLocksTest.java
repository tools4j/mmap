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
import org.tools4j.mmap.core.internal.OS;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.queue.admin.QueueAdmin;
import org.tools4j.mmap.queue.api.Appender;
import org.tools4j.mmap.queue.api.Queue;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * Unit test for {@link QueueLocks}, through {@link QueueAdminImpl}.
 */
class QueueLocksTest {
    /** Locks the file given as argument exclusively, prints "locked" and holds the lock until its input ends */
    private static final String LOCK_HOLDER = """
            import java.nio.channels.FileChannel;
            import java.nio.file.Path;
            import java.nio.file.StandardOpenOption;

            public class LockHolder {
                public static void main(String[] args) throws Exception {
                    try (FileChannel channel = FileChannel.open(Path.of(args[0]), StandardOpenOption.READ,
                            StandardOpenOption.WRITE)) {
                        channel.lock();
                        System.out.println("locked");
                        System.in.read();
                    }
                }
            }
            """;

    @TempDir
    Path tempDir;

    @Test
    void breaksLocksRecreatingTheLockFiles() throws IOException {
        final File dir = createQueue();
        final QueueFiles files = new QueueFiles(dir);
        final List<Object> keys = fileKeys(files.listLockFiles());
        assertEquals(List.of("queue_data_0.lck", "queue_head.lck", "queue_open.lck", "queue_read.lck",
                "queue_writ.lck"), names(files.listLockFiles()), "no lock files for the meta and sync files");
        if (!OS.WINDOWS) {
            //NOTE: keeps the old inodes, which Linux would reuse for the new files
            final Path old = Files.createDirectory(tempDir.resolve("old"));
            for (final File file : files.listLockFiles()) {
                Files.createLink(old.resolve(file.getName()), file.toPath());
            }
        }
        assertArrayEquals(new File[0], QueueAdmin.of(dir).breakLocks(), "none locked");
        assertEquals(List.of("queue_open.lck", "queue_read.lck", "queue_writ.lck"), names(files.listLockFiles()),
                "lock files guarding file growth created again when needed");
        if (!OS.WINDOWS) {
            //NOTE: on Windows, file keys are paths
            for (final Object key : fileKeys(files.listLockFiles())) {
                assertFalse(keys.contains(key), "new file " + key);
            }
        }
        appendEntry(dir);
        assertEquals(2, QueueAdmin.of(dir).size());
    }

    @Test
    void breaksLocksOfAnotherProcess() throws Exception {
        assumeFalse(OS.WINDOWS, "a lock file open in another process cannot be deleted on Windows");
        final File dir = createQueue();
        final QueueFiles files = new QueueFiles(dir);
        final Path source = tempDir.resolve("LockHolder.java");
        Files.writeString(source, LOCK_HOLDER);
        final String java = ProcessHandle.current().info().command().orElse("java");
        final Process holder = new ProcessBuilder(java, source.toString(), files.writerLockFile().toString())
                .redirectErrorStream(true).start();
        try {
            final BufferedReader output = new BufferedReader(new InputStreamReader(holder.getInputStream(),
                    StandardCharsets.UTF_8));
            assertEquals("locked", output.readLine());
            final IllegalStateException e = assertThrows(IllegalStateException.class, () -> appendEntry(dir));
            assertTrue(e.getMessage().startsWith("Queue writer lock " + files.writerLockFile() + " is held " +
                    "exclusively"), e.getMessage());
            assertTrue(e.getMessage().endsWith("if no process on any host uses the queue any more, run 'mmap-admin " +
                    dir + " break-locks'; see docs/crash-recovery.md"), e.getMessage());
            assertArrayEquals(new File[] {files.writerLockFile()}, QueueAdmin.of(dir).breakLocks());
            appendEntry(dir);
            assertEquals(2, QueueAdmin.of(dir).size(), "the lock on the deleted file no longer excludes");
        } finally {
            holder.getOutputStream().close();
            if (!holder.waitFor(10, TimeUnit.SECONDS)) {
                holder.destroyForcibly();
            }
        }
    }

    @Test
    void refusesToBreakLocksOfQueueInUseInThisProcess() {
        final File dir = createQueue();
        try (final Queue ignored = Queue.open(dir, OpenMode.READ_WRITE)) {
            final IllegalStateException e = assertThrows(IllegalStateException.class,
                    () -> QueueAdmin.of(dir).breakLocks());
            assertTrue(e.getMessage().startsWith("Locks of queue 'queue' cannot be broken, as it is in use in this " +
                    "process"), e.getMessage());
        }
        assertArrayEquals(new File[0], QueueAdmin.of(dir).breakLocks(), "none locked once closed");
    }

    private File createQueue() {
        final File dir = tempDir.resolve("queue").toFile();
        Queue.open(dir, OpenMode.CREATE).close();
        appendEntry(dir);
        return dir;
    }

    private static void appendEntry(final File dir) {
        try (final Queue queue = Queue.open(dir, OpenMode.READ_WRITE);
             final Appender appender = queue.createAppender()) {
            appender.append("entry".getBytes(StandardCharsets.US_ASCII));
        }
    }

    private static List<String> names(final File[] files) {
        final List<String> names = new ArrayList<>();
        for (final File file : files) {
            names.add(file.getName());
        }
        names.sort(null);
        return names;
    }

    private static List<Object> fileKeys(final File[] files) throws IOException {
        final List<File> sorted = new ArrayList<>(List.of(files));
        sorted.sort(null);
        final List<Object> keys = new ArrayList<>();
        for (final File file : sorted) {
            keys.add(Files.readAttributes(file.toPath(), BasicFileAttributes.class).fileKey());
        }
        return keys;
    }
}
