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

import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.Objects.requireNonNull;

/**
 * The guard of a lock file and the data files it guards, shared by the open {@link LockFile} handles of the lock file
 * in this JVM: the lock file's channels, opened on first use and closed when the last handle is closed, the
 * {@link LockState lock state}, the {@link Hints hints} about the guarded files, each managing its own state, and the
 * number of syncs of the guarded files.
 * {@link #handles} counts the open handles and is zero once closing, when the instance is never used again, but
 * replaced by a new one once removed.
 * <p>
 * The file is identified before it is opened, by its device and inode, so that no second descriptor of it is ever
 * opened, or by its real path on Windows, which has no such key, and where a second channel on the same file is
 * harmless, as its locks belong to the Windows handle. Lock files are never replaced while open, and always accessed
 * through the same path on Windows.
 * <p>
 * The registry is a copy-on-write array: finding a guard scans it, and registering or removing one copies it, so each
 * open and close of a lock file costs O(n) for n guards, plus O(n) garbage when the array changes; locking never
 * touches it. A queue has a few guards in a JVM, one per lock file open for writing (the open, writer and reader
 * locks, the header stream and the payload files of its appender IDs), so hundreds of queues cost a few microseconds
 * per file opened, about as much as identifying the file. Thousands of queues in one JVM would want a map with
 * O(log n) access instead, for instance a {@link java.util.concurrent.ConcurrentSkipListMap}, lock free, keyed by
 * device and inode read through the {@code unix:dev,ino} attributes, as the JDK's file key is not comparable.
 */
final class FileGuard {
    /** The guards of the lock files with open handles in this JVM, an array replaced on change */
    private static final AtomicReference<FileGuard[]> GUARDS = new AtomicReference<>(new FileGuard[0]);

    private final Object key;
    /** The number of open handles, zero once closing */
    private final AtomicInteger handles = new AtomicInteger(1);
    /** True while a channel is opened, so that no channel is opened twice and none closed as a duplicate */
    private final AtomicBoolean opening = new AtomicBoolean();
    private volatile FileChannel readOnly;
    private volatile FileChannel readWrite;
    /** The syncs of the guarded files in this JVM, for instance to touch pages again, which syncing write-protects */
    private final AtomicLong syncCount = new AtomicLong();

    final File file;
    final LockState lock;
    final Hints hints = new Hints();

    private FileGuard(final Object key, final File file) {
        this.key = requireNonNull(key);
        this.file = requireNonNull(file);
        this.lock = new LockState(file);
    }

    /** Returns the guard of the lock file, retained, registering a new one unless one is registered, lock free */
    static FileGuard retain(final File file) throws IOException {
        final Object key = key(file.toPath());
        FileGuard created = null;
        while (true) {
            final FileGuard[] guards = GUARDS.get();
            final FileGuard existing = find(guards, key);
            if (existing != null) {
                if (existing.retain()) {
                    return existing;
                }
                //NOTE: closing, removed once its channels are closed, which takes a system call each
                Thread.onSpinWait();
                continue;
            }
            if (created == null) {
                created = new FileGuard(key, file);
            }
            final FileGuard[] next = Arrays.copyOf(guards, guards.length + 1);
            next[guards.length] = created;
            if (GUARDS.compareAndSet(guards, next)) {
                return created;
            }
        }
    }

    /** Returns whether a guard of the lock file is registered, i.e. a handle of it is open in this JVM */
    static boolean registered(final File file) throws IOException {
        return file.exists() && find(GUARDS.get(), key(file.toPath())) != null;
    }

    /** The key identifying the file without opening it: device and inode, or the real path if not available */
    private static Object key(final Path path) throws IOException {
        final Object fileKey = Files.readAttributes(path, BasicFileAttributes.class).fileKey();
        return fileKey != null ? fileKey : path.toRealPath();
    }

    private static FileGuard find(final FileGuard[] guards, final Object key) {
        for (final FileGuard guard : guards) {
            if (guard.key.equals(key)) {
                return guard;
            }
        }
        return null;
    }

    private boolean retain() {
        int count;
        do {
            count = handles.get();
            if (count == 0) {
                return false;
            }
        } while (!handles.compareAndSet(count, count + 1));
        return true;
    }

    /** Counts a sync of a guarded file, after it completed */
    void countSync() {
        syncCount.getAndIncrement();
    }

    /** Returns the number of syncs of the guarded files completed so far */
    long syncCount() {
        return syncCount.getOpaque();
    }

    /** Returns the channel to use, opening it unless open already */
    FileChannel channel(final boolean writable) throws IOException {
        while (true) {
            final FileChannel channel = openChannel(writable);
            if (channel != null) {
                return channel;
            }
            if (opening.compareAndSet(false, true)) {
                try {
                    final FileChannel reopened = openChannel(writable);
                    return reopened != null ? reopened : newChannel(writable);
                } finally {
                    opening.set(false);
                }
            }
            Thread.onSpinWait();
        }
    }

    private FileChannel openChannel(final boolean writable) {
        final FileChannel channel = readWrite;
        return channel != null || writable ? channel : readOnly;
    }

    /** Opens a new channel, while {@link #opening} is set */
    private FileChannel newChannel(final boolean writable) throws IOException {
        if (writable) {
            final FileChannel channel = FileChannel.open(file.toPath(), StandardOpenOption.READ,
                    StandardOpenOption.WRITE);
            readWrite = channel;
            return channel;
        }
        final FileChannel channel = FileChannel.open(file.toPath(), StandardOpenOption.READ);
        readOnly = channel;
        return channel;
    }

    /**
     * Releases a handle, closing the channels and removing this guard if it was the last one; no lock can be held
     * through the channels then, and no channel is being opened.
     */
    void release() throws IOException {
        if (handles.decrementAndGet() > 0) {
            return;
        }
        try {
            closeChannels();
        } finally {
            remove();
        }
    }

    private void closeChannels() throws IOException {
        final IOException failure = close(readOnly, null);
        final IOException secondFailure = close(readWrite, failure);
        if (secondFailure != null) {
            throw secondFailure;
        }
    }

    /** Closes the channel if open, returning the first failure, adding a later one to it as suppressed */
    private static IOException close(final FileChannel channel, final IOException failure) {
        if (channel == null) {
            return failure;
        }
        try {
            channel.close();
            return failure;
        } catch (final IOException e) {
            if (failure == null) {
                return e;
            }
            failure.addSuppressed(e);
            return failure;
        }
    }

    private void remove() {
        FileGuard[] guards;
        FileGuard[] next;
        do {
            guards = GUARDS.get();
            final int index = indexOf(guards, this);
            next = new FileGuard[guards.length - 1];
            System.arraycopy(guards, 0, next, 0, index);
            System.arraycopy(guards, index + 1, next, index, next.length - index);
        } while (!GUARDS.compareAndSet(guards, next));
    }

    private static int indexOf(final FileGuard[] guards, final FileGuard guard) {
        for (int i = 0; i < guards.length; i++) {
            if (guards[i] == guard) {
                return i;
            }
        }
        return -1;
    }

    /**
     * The lock state of the file in this JVM: as threads of the same process never exclude each other through OS
     * locks, and the first release by any thread releases the lock for all, the OS lock is taken by the first holder in
     * this JVM and released by the last one. {@link #holders} is the only synchronisation point, the owner's descriptor
     * and dispatcher are plain fields written before and read after transitions of it.
     */
    static final class LockState {
        private static final int FREE = 0;
        private static final int EXCLUSIVE = -1;
        private static final int ACQUIRING = -2;
        private static final int RELEASING = -3;

        private final File file;
        /** FREE, the number of shared holders if positive, or EXCLUSIVE, ACQUIRING or RELEASING */
        private final AtomicInteger holders = new AtomicInteger(FREE);
        /** The descriptor that took the OS lock, to release it through the same descriptor, as Windows requires */
        private FileDescriptor ownerFd;
        private Object ownerDispatcher;

        private LockState(final File file) {
            this.file = requireNonNull(file);
        }

        boolean lockedExclusively() {
            return holders.get() == EXCLUSIVE;
        }

        /**
         * Makes one attempt to acquire the lock, taking the OS lock through the given descriptor if this is the first
         * holder, spinning only while another handle of the file in this JVM acquires or releases the OS lock, which
         * takes no longer than a system call.
         */
        boolean tryLock(final FileDescriptor fd, final Object dispatcher, final boolean shared) {
            while (true) {
                final int count = holders.get();
                if (count == ACQUIRING || count == RELEASING) {
                    Thread.onSpinWait();
                    continue;
                }
                if (shared && count > 0) {
                    if (holders.compareAndSet(count, count + 1)) {
                        return true;
                    }
                    continue;
                }
                if (count == FREE) {
                    if (holders.compareAndSet(FREE, ACQUIRING)) {
                        return tryLockFile(fd, dispatcher, shared);
                    }
                    continue;
                }
                return false;
            }
        }

        /** Takes the OS lock while the state is ACQUIRING, leaving the state locked if successful, else free */
        private boolean tryLockFile(final FileDescriptor fd, final Object dispatcher, final boolean shared) {
            boolean locked = false;
            try {
                final int result = FileChannels.lock(dispatcher, fd, shared);
                locked = result == FileChannels.LOCKED || result == FileChannels.RET_EX_LOCK;
            } catch (final IOException e) {
                throw new IllegalStateException("Unexpected exception while attempting to acquire file lock for " +
                        file, e);
            } finally {
                if (locked) {
                    ownerFd = fd;
                    ownerDispatcher = dispatcher;
                    holders.set(shared ? 1 : EXCLUSIVE);
                } else {
                    holders.set(FREE);
                }
            }
            return locked;
        }

        /** Releases the lock held by the calling thread, the OS lock if it is the last holder in this JVM */
        void unlock() {
            while (true) {
                final int count = holders.get();
                assert count != FREE : "file is not locked";
                if (count > 1) {
                    if (holders.compareAndSet(count, count - 1)) {
                        return;
                    }
                } else if ((count == 1 || count == EXCLUSIVE) && holders.compareAndSet(count, RELEASING)) {
                    unlockFile();
                    return;
                } else {
                    Thread.onSpinWait();
                }
            }
        }

        /** Releases the OS lock through the descriptor that took it, while the state is RELEASING */
        private void unlockFile() {
            final FileDescriptor fd = ownerFd;
            final Object dispatcher = ownerDispatcher;
            ownerFd = null;
            ownerDispatcher = null;
            try {
                FileChannels.release(dispatcher, fd);
            } catch (final IOException e) {
                throw new IllegalStateException("Unexpected exception while releasing file lock for " + file, e);
            } finally {
                holders.set(FREE);
            }
        }
    }

    /**
     * What was found out about the guarded files, for instance a file system without native allocation, as bit flags
     * that are only ever added, independently of the lock.
     */
    static final class Hints {
        private static final long NO_FALLOCATE = 1;
        /** Atomic access to {@link #bits}: acquire to read, bitwise or with release to add */
        private static final VarHandle BITS;

        static {
            try {
                BITS = MethodHandles.lookup().findVarHandle(Hints.class, "bits", long.class);
            } catch (final ReflectiveOperationException e) {
                throw new IllegalStateException("Cannot access the hints of the file guard", e);
            }
        }

        @SuppressWarnings("unused")//accessed through BITS
        private long bits;

        private Hints() {}

        /** Returns true if the file system of the guarded files was found not to support fallocate */
        boolean fallocateUnsupported() {
            return ((long) BITS.getAcquire(this) & NO_FALLOCATE) != 0;
        }

        void setFallocateUnsupported() {
            BITS.getAndBitwiseOrRelease(this, NO_FALLOCATE);
        }
    }
}
