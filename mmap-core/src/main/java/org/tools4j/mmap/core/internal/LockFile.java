/*
 * The MIT License (MIT)
 *
 * Copyright (c) 2016-2027 tools4j.org (Marco Terzer, Anton Anufriev)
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

import org.tools4j.mmap.core.idle.Idler;
import org.tools4j.mmap.core.unsafe.FileChannelInternals;

import java.io.Closeable;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.util.Objects.requireNonNull;

/**
 * A handle of a lock file, an empty file serving as a lock only, through which exclusive and shared whole-file locks
 * are taken, excluding other processes as well as other threads of this JVM, waiting until a lock is available or a
 * timeout occurs, or with {@link #tryLock()} and {@link #tryLockShared()} only if available right away. Waiting backs
 * off with {@link Idler#backoff()}, spinning and yielding first, so that the usual lock held for microseconds is taken
 * right after its release, then parking up to a millisecond, for a lock held longer, for instance while another process
 * initialises a file.
 * <p>
 * Lock files are never read or written, and files holding data are never locked: OS locks belong to the process on
 * POSIX systems, and closing <i>any</i> descriptor of a file releases all locks of the process on it, so a lock on a
 * data file would be lost as soon as any code of this process closed the file, for instance after reading it. Data
 * files are guarded by the lock file named after them by {@link #fileFor(File)}.
 * <p>
 * Handles are opened through {@link #openReadWrite(File)}, as exclusive locks need, or {@link #openReadOnly(File)},
 * which suffices for shared locks. The handles of a file in this JVM share its guard, which owns the file's channels,
 * at most one for reading and one for reading and writing, closed once all handles are closed, when no lock can be held
 * through them; so locks may be held for long, for instance for the lifetime of a queue instance, while other handles
 * of the file are opened and closed. As threads of the same process never exclude each other through OS locks, and the
 * first release by any thread releases the lock for all, the guard also holds the lock state: the OS lock is taken by
 * the first holder in this JVM and released by the last one. The guard further remembers what was found out about the
 * files it guards, for instance a file system without native allocation, see
 * {@link FileChannels#allocate(LockFile, FileChannel, long, long, boolean)}.
 * <p>
 * All locks on a lock file within this JVM must be taken through handles of this class, and no other code of this JVM
 * may open a lock file; a lock taken through the JDK API in the same JVM is not excluded.
 * <p>
 * Locking and unlocking allocate nothing, unlike {@link FileChannel#tryLock(long, long, boolean)}, which creates a
 * {@code FileLock} and entries in the JDK's lock table on every call: the OS lock is taken through the JDK's internal
 * file dispatcher, the same one {@code tryLock} uses, so it excludes processes locking the file through the JDK API.
 * Opening allocates the handle and the file attributes identifying the file; the first handle of a file in this JVM
 * also allocates the guard of the file, its channels, and a copy of the lock-free registry of guards, an array grown by
 * one, and shrunk by one again when the last handle of the file is closed. This happens once per opened handle, off the
 * hot path.
 */
public final class LockFile implements Closeable {
    /** The file ending of lock files */
    public static final String ENDING = ".lck";
    /** The time {@link #lock()} and {@link #lockShared()} wait for the lock */
    public static final long DEFAULT_MAX_WAIT_MILLIS = 5_000;
    private static final Idler BACKOFF = Idler.backoff();

    /** The guard shared by the handles of the lock file in this JVM */
    final FileGuard guard;
    private final FileDescriptor fd;
    private final Object dispatcher;
    private final AtomicBoolean closed = new AtomicBoolean();

    private LockFile(final FileGuard guard, final FileChannel channel) {
        this.guard = requireNonNull(guard);
        this.fd = FileChannelInternals.fileDescriptor(channel);
        this.dispatcher = FileChannelInternals.dispatcher(channel);
    }

    /**
     * Returns the lock file guarding the given data file, or the files of a stream of rolling files given their base
     * file: the file in the same directory named like the given one, with the name's ending replaced by
     * {@link #ENDING}, or with it appended if the name has no ending, so that {@code data.mmq} is guarded by
     * {@code data.lck}. Files whose names differ only in their ending share their lock file, which only makes their
     * locks wait for each other.
     *
     * @param file the data file
     * @return the lock file guarding it
     * @throws IllegalArgumentException if the file is a lock file itself
     */
    public static File fileFor(final File file) {
        final String name = file.getName();
        if (name.endsWith(ENDING)) {
            throw new IllegalArgumentException("A lock file is not guarded by a lock file: " + file);
        }
        final int dotIndex = name.lastIndexOf('.');
        final String stem = dotIndex < 0 ? name : name.substring(0, dotIndex);
        return new File(file.getParentFile(), stem + ENDING);
    }

    /**
     * Returns whether a handle of the lock file is open in this JVM, locked or not.
     *
     * @param file the lock file
     * @return true if a handle is open, false if none is or the file does not exist
     * @throws IOException if the file cannot be identified
     */
    public static boolean isOpen(final File file) throws IOException {
        return FileGuard.registered(file);
    }

    /**
     * Opens a handle of the lock file for reading and writing, creating the file if it does not exist, as needed for
     * exclusive locks; the channel is shared with the other handles of the file in this JVM.
     *
     * @param file the lock file
     * @return the handle, to be closed
     * @throws IOException if the file cannot be created, opened or identified
     */
    public static LockFile openReadWrite(final File file) throws IOException {
        if (!file.exists() && !file.createNewFile() && !file.exists()) {
            throw new IOException("Lock file was not created: " + file);
        }
        return open(file, true);
    }

    /**
     * Opens a handle of the existing lock file for reading, as needed for shared locks; the channel is shared with the
     * other handles of the file in this JVM, which use the channel for reading and writing if there is one.
     *
     * @param file the lock file
     * @return the handle, to be closed
     * @throws IOException if the file does not exist, or cannot be opened or identified
     */
    public static LockFile openReadOnly(final File file) throws IOException {
        return open(file, false);
    }

    private static LockFile open(final File file, final boolean writable) throws IOException {
        final FileGuard guard = FileGuard.retain(file);
        try {
            return new LockFile(guard, guard.channel(writable));
        } catch (final IOException | RuntimeException e) {
            Closeables.closeOnFailure(guard::release, e);
            throw e;
        }
    }

    /**
     * Acquires an exclusive lock, which requires a handle opened for reading and writing; released with
     * {@link #unlock()}.
     *
     * @throws IllegalStateException if the lock could not be acquired in time, acquiring it failed, or the thread was
     *                               interrupted while waiting, keeping its interrupt status
     */
    public void lock() {
        lock(false, DEFAULT_MAX_WAIT_MILLIS);
    }

    /**
     * Acquires a shared lock; released with {@link #unlock()}.
     *
     * @throws IllegalStateException if the lock could not be acquired in time, acquiring it failed, or the thread was
     *                               interrupted while waiting, keeping its interrupt status
     */
    public void lockShared() {
        lock(true, DEFAULT_MAX_WAIT_MILLIS);
    }

    /**
     * Acquires an exclusive lock if it is available right away, without waiting, which requires a handle opened for
     * reading and writing; released with {@link #unlock()}.
     *
     * @return true if the lock was acquired, and false if another process or this JVM holds a lock on the file
     * @throws IllegalStateException if acquiring the lock failed
     */
    public boolean tryLock() {
        return tryLock(false);
    }

    /**
     * Acquires a shared lock if it is available right away, without waiting; released with {@link #unlock()}.
     *
     * @return true if the lock was acquired, and false if another process or this JVM holds an exclusive lock
     * @throws IllegalStateException if acquiring the lock failed
     */
    public boolean tryLockShared() {
        return tryLock(true);
    }

    /**
     * Acquires an exclusive lock, waiting at most the given time, which requires a handle opened for reading and
     * writing; released with {@link #unlock()}.
     *
     * @param maxWaitMillis the maximum time to wait, in milliseconds
     * @return true if the lock was acquired, and false if it was not available in time
     * @throws IllegalStateException if acquiring the lock failed, or the thread was interrupted while waiting, keeping
     *                               its interrupt status
     */
    public boolean tryLock(final long maxWaitMillis) {
        return tryLock(false, maxWaitMillis);
    }

    /**
     * Acquires a shared lock, waiting at most the given time; released with {@link #unlock()}.
     *
     * @param maxWaitMillis the maximum time to wait, in milliseconds
     * @return true if the lock was acquired, and false if it was not available in time
     * @throws IllegalStateException if acquiring the lock failed, or the thread was interrupted while waiting, keeping
     *                               its interrupt status
     */
    public boolean tryLockShared(final long maxWaitMillis) {
        return tryLock(true, maxWaitMillis);
    }

    private boolean tryLock(final boolean shared) {
        return guard.lock.tryLock(fd, dispatcher, shared);
    }

    void lock(final boolean shared, final long maxWaitMillis) {
        if (!tryLock(shared, maxWaitMillis)) {
            throw new IllegalStateException("Timeout after " + maxWaitMillis + " ms while waiting for file lock " +
                    "for " + guard.file + ": another process holds the lock, or a host that crashed left a stale " +
                    "lock on a network file system");
        }
    }

    private boolean tryLock(final boolean shared, final long maxWaitMillis) {
        final long endTime = System.currentTimeMillis() + maxWaitMillis;
        int idleCount = 0;
        while (true) {
            if (tryLock(shared)) {
                return true;
            }
            if (System.currentTimeMillis() >= endTime) {
                return false;
            }
            idleCount = BACKOFF.idle(idleCount);
            if (Thread.interrupted()) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for file lock for " + guard.file);
            }
        }
    }

    /**
     * Releases the exclusive or shared lock acquired by this thread through {@link #lock()} or {@link #lockShared()},
     * through this or another handle of the file in this JVM.
     *
     * @throws IllegalStateException if releasing the lock failed
     */
    public void unlock() {
        guard.lock.unlock();
    }

    /**
     * Counts a completed sync of a file guarded by the lock file, in the {@linkplain #syncCount() sync count} shared by
     * all handles of the lock file; called by whoever synced a mapping of the file. Allocates nothing.
     */
    public void countSync() {
        guard.countSync();
    }

    /**
     * Returns the number of syncs of the files guarded by the lock file completed so far in this JVM, as
     * {@linkplain #countSync() counted} with any handle of the file, for instance to touch pages again, which syncing
     * write-protects. Counted as long as a handle of the file is open, from zero again after all were closed.
     *
     * @return the number of syncs completed
     */
    public long syncCount() {
        return guard.syncCount();
    }

    /**
     * Returns true once {@link #close()} was invoked.
     *
     * @return true if closed
     */
    public boolean isClosed() {
        return closed.get();
    }

    /**
     * Closes this handle unless closed already, invoked after releasing the lock held through it; closes the channels
     * of the file once all its handles are closed, when no lock can be held through them, without waiting. Thread-safe:
     * only the first invocation closes.
     *
     * @throws IOException if closing a channel fails
     */
    @Override
    public void close() throws IOException {
        if (closed.compareAndSet(false, true)) {
            guard.release();
        }
    }

    @Override
    public String toString() {
        return "LockFile:file=" + guard.file + "|closed=" + isClosed();
    }
}
