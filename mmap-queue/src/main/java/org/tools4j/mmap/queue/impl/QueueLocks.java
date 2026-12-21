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

import org.tools4j.mmap.core.internal.LockFile;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Breaking the locks of a queue left by processes that cannot release them, typically the stale locks of a host that
 * crashed on a network file system, see docs/crash-recovery.md.
 */
enum QueueLocks {
    ;

    /**
     * Returns the advice ending the messages of locks that may be stale.
     *
     * @param directory the queue directory
     * @return the advice to break the locks
     */
    static String breakLocksAdvice(final File directory) {
        return "if no process on any host uses the queue any more, run 'mmap-admin " + directory.getAbsolutePath() +
                " break-locks'; see docs/crash-recovery.md";
    }

    /**
     * Breaks the locks of the queue, which is only safe if no process on any host uses it: tries to lock each lock file
     * exclusively, to tell which ones are locked, then deletes all lock files and creates the open, writer and reader
     * lock files anew, so that locks held on the deleted files no longer exclude anyone. The lock files guarding file
     * growth are created again when needed. Allocates the lists and handles, once per call.
     *
     * @param files the queue files
     * @return the lock files that were locked, by a process of any host, or stale
     * @throws IllegalStateException if a lock file of the queue is open in this JVM, or locking, deleting or creating a
     *                               lock file fails
     */
    static File[] breakLocks(final QueueFiles files) {
        final File[] lockFiles = files.listLockFiles();
        Arrays.sort(lockFiles);
        try {
            for (final File file : lockFiles) {
                if (LockFile.isOpen(file)) {
                    throw new IllegalStateException("Locks of queue '" + files.queueName() + "' cannot be broken, " +
                            "as it is in use in this process: " + file);
                }
            }
            final List<File> locked = new ArrayList<>();
            for (final File file : lockFiles) {
                if (!tryLock(file)) {
                    locked.add(file);
                }
            }
            for (final File file : lockFiles) {
                try {
                    Files.delete(file.toPath());
                } catch (final IOException e) {
                    throw new IllegalStateException("Deleting lock file " + file + " failed, it may still be open on " +
                            "the file server, which can close it: " + e, e);
                }
            }
            files.createLockFiles();
            return locked.toArray(new File[0]);
        } catch (final IOException e) {
            throw new IllegalStateException("Breaking the locks of queue '" + files.queueName() + "' failed: " + e, e);
        }
    }

    /** Returns whether the lock file can be locked exclusively, releasing the lock at once */
    private static boolean tryLock(final File file) throws IOException {
        try (final LockFile lock = LockFile.openReadWrite(file)) {
            if (lock.tryLock()) {
                lock.unlock();
                return true;
            }
            return false;
        }
    }
}
