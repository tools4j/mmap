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

import org.tools4j.mmap.core.unsafe.Unsafe;
import org.tools4j.mmap.core.unsafe.UnsafeAccess;

import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.channels.FileChannel;
import java.nio.channels.FileChannel.MapMode;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.atomic.AtomicLongArray;

import static org.tools4j.mmap.core.internal.CacheLines.CACHE_LINE_LENGTH;

/**
 * Maps, unmaps, syncs and locks files without allocating, through the JDK's internal file channel implementation and
 * its file dispatcher, reached through the trusted lookup; mapping goes through the file dispatcher on Java 21 or
 * later, and through the file channel implementation on Java 17, syncing through the internals behind
 * {@link java.nio.MappedByteBuffer#force(int, int) MappedByteBuffer.force(..)}. All internals are reached through
 * method handles typed with public types only, so that they are invoked exactly, without boxing or allocation. File
 * space is allocated natively with {@code fallocate} through FFM, on 64-bit Linux with Java 22 or later.
 * <p>
 * Locking is package-private: all locks are taken on lock files through {@link LockFile}, which needs to see them all,
 * since OS locks belong to the process. Allocating is public only with the handle of the lock file guarding the data
 * file, its lock held exclusively, whose guard remembers a file system without native allocation. Mapping and unmapping
 * are public, for the file mappers, which pass the same length to unmap as to map, and so is syncing. The bytes
 * currently mapped and the number of mappings are counted, for {@link #mappedBytes()} and {@link #mappingCount()}.
 */
@Unsafe
public enum FileChannels {
    ;
    /** Result of {@link #lock(Object, FileDescriptor, boolean)}: locked as requested */
    static final int LOCKED = 0;
    /** Result of {@link #lock(Object, FileDescriptor, boolean)}: locked exclusively, though a shared lock was requested */
    static final int RET_EX_LOCK = 1;

    private static final int MAP_READ_ONLY = 0;
    private static final int MAP_READ_WRITE = 1;
    private static final int MAP_PRIVATE = 2;

    //NOTE: bytes and count share a cache line, written together on the rare map and unmap, padded on both sides with
    //      a cache line, as array objects are only 8-byte aligned, so that no other data shares their line(s)
    private static final int COUNTER_PADDING = CACHE_LINE_LENGTH / Long.BYTES;
    private static final int MAPPED_BYTES = COUNTER_PADDING;
    private static final int MAPPING_COUNT = COUNTER_PADDING + 1;
    private static final AtomicLongArray COUNTERS = new AtomicLongArray(MAPPING_COUNT + 1 + COUNTER_PADDING);

    /**
     * Returns the number of bytes currently mapped through {@link #map(FileChannel, MapMode, long, long)} or
     * {@link ContiguousMappings} and not unmapped yet, the virtual address space taken by mappings of this library, not
     * the memory they use.
     *
     * @return the bytes currently mapped
     */
    public static long mappedBytes() {
        return COUNTERS.get(MAPPED_BYTES);
    }

    /**
     * Returns the number of mappings currently mapped through {@link #map(FileChannel, MapMode, long, long)} or
     * {@link ContiguousMappings} and not unmapped yet, a contiguous mapping counting as one.
     *
     * @return the number of mappings currently mapped
     */
    public static long mappingCount() {
        return COUNTERS.get(MAPPING_COUNT);
    }

    /**
     * Map a range of a file and return the address at which the range begins.
     *
     * @param fileChannel to be mapped.
     * @param mode        for the mapped region.
     * @param offset      within the file the mapped region should start.
     * @param length      of the mapped region.
     * @return the address at which the mapping starts.
     * @throws UncheckedIOException if mapping fails with an I/O error
     */
    public static long map(final FileChannel fileChannel,
                           final MapMode mode,
                           final long offset,
                           final long length) {
        final long address;
        try {
            address = (long) Internals.MAP.invokeExact(fileChannel, protection(mode), offset, length, false);
        } catch (final IOException ex) {
            throw new UncheckedIOException("Failed to map " + length + " bytes at offset " + offset + " with mode " +
                    mode, ex);
        } catch (final RuntimeException | Error ex) {
            throw ex;
        } catch (final Throwable ex) {
            throw new IllegalStateException("Failed to map " + length + " bytes at offset " + offset + " with mode " +
                    mode, ex);
        }
        countMapped(length);
        return address;
    }

    /**
     * Unmap a region of a file.
     *
     * @param address     at which the mapping begins.
     * @param length      of the mapped region.
     * @throws UncheckedIOException if unmapping fails with an I/O error
     */
    public static void unmap(final long address, final long length) {
        try {
            Internals.UNMAP.invokeExact(address, length);
        } catch (final IOException ex) {
            throw new UncheckedIOException("Failed to unmap " + length + " bytes at address " + address, ex);
        } catch (final RuntimeException | Error ex) {
            throw ex;
        } catch (final Throwable ex) {
            throw new IllegalStateException("Failed to unmap " + length + " bytes at address " + address, ex);
        }
        countUnmapped(length);
    }

    static void countMapped(final long length) {
        COUNTERS.getAndAdd(MAPPED_BYTES, length);
        COUNTERS.getAndIncrement(MAPPING_COUNT);
    }

    static void countUnmapped(final long length) {
        COUNTERS.getAndAdd(MAPPED_BYTES, -length);
        COUNTERS.getAndDecrement(MAPPING_COUNT);
    }

    /**
     * Writes the modified pages in the given range of a mapping of the file to the storage device, and waits until
     * they are written: {@code msync} with {@code MS_SYNC} on Linux and macOS, on macOS without flushing the
     * drive's write cache, and {@code FlushViewOfFile} followed by {@code FlushFileBuffers} of the channel's file on
     * Windows. The
     * range may start and end anywhere in the mapping, it is extended to whole pages. Allocates nothing if successful.
     * A completed sync is counted in the {@linkplain LockFile#syncCount() sync count} of the lock file.
     *
     * @param lock        a handle of the lock file guarding the mapped file, or null if the file has none, which then
     *                    counts no syncs
     * @param fileChannel the channel of the mapped file, needed on Windows only
     * @param address     the address of the range, in a mapping of the file mapped through
     *                    {@link #map(FileChannel, MapMode, long, long)}
     * @param length      the length of the range, not beyond the end of the mapping
     * @throws UncheckedIOException if writing fails with an I/O error, for instance if the disk is full
     */
    public static void force(final LockFile lock, final FileChannel fileChannel, final long address,
                             final long length) {
        try {
            Internals.FORCE.invokeExact(fileChannel, address, false, 0L, length);
        } catch (final UncheckedIOException ex) {
            throw new UncheckedIOException("Failed to sync " + length + " bytes at address " + address,
                    ex.getCause());
        } catch (final RuntimeException | Error ex) {
            throw ex;
        } catch (final Throwable ex) {
            throw new IllegalStateException("Failed to sync " + length + " bytes at address " + address, ex);
        }
        if (lock != null) {
            lock.guard.countSync();
        }
    }

    /**
     * Syncs the given directory, so that the files created, renamed or deleted in it are on the storage device, with
     * {@code fsync} of the directory on Linux and macOS; does nothing on Windows, where directories cannot be opened
     * as files, and the file system syncs their metadata with the files. Allocates.
     *
     * @param directory the directory to sync
     * @throws UncheckedIOException if opening or syncing the directory fails with an I/O error
     */
    public static void forceDirectory(final File directory) {
        if (OS.WINDOWS) {
            return;
        }
        //a directory opens for reading only (EISDIR otherwise), and fsync needs no write access
        try (FileChannel channel = FileChannel.open(directory.toPath(), StandardOpenOption.READ)) {
            channel.force(true);
        } catch (final IOException ex) {
            throw new UncheckedIOException("Failed to sync directory " + directory, ex);
        }
    }

    /**
     * Allocates the given range of a data file natively with {@code fallocate}, so that it reads as zero, extending the
     * file if the range ends beyond it, while holding the exclusive lock of the lock file guarding it, through the
     * given or another handle of the lock file in this JVM. Remembers in the lock file's guard when the file system
     * does not support it, and then skips further attempts for the files it guards while the lock file is open in this
     * JVM, as they are in the same directory. Allocates nothing if successful.
     *
     * @param exclusiveLock       the handle of the lock file guarding the data file, its lock held exclusively
     * @param dataChannel         the channel of the data file, open for writing
     * @param position            the start of the range
     * @param length              the length of the range, positive
     * @param withoutNativeAccess true to allocate also if native access is not enabled, as long as the JVM allows it
     *                            with a warning of its own, false to allocate only if native access is enabled
     * @return {@link FileAllocation#ALLOCATED}, or why the range was not allocated, so that the caller writes zeros
     * @throws IOException if allocating fails other than by not being supported, for instance if the disk is full
     */
    public static FileAllocation allocate(final LockFile exclusiveLock, final FileChannel dataChannel,
                                          final long position, final long length, final boolean withoutNativeAccess)
            throws IOException {
        return allocate(exclusiveLock, dataChannel, position, length, withoutNativeAccess, FileChannels::allocate);
    }

    /** Allocates through the given allocation, for tests */
    static FileAllocation allocate(final LockFile exclusiveLock, final FileChannel dataChannel, final long position,
                                   final long length, final boolean withoutNativeAccess, final Allocation allocation)
            throws IOException {
        final FileGuard guard = exclusiveLock.guard;
        assert guard.lock.lockedExclusively() : "lock file is not locked exclusively";
        if (guard.hints.fallocateUnsupported()) {
            return FileAllocation.SKIPPED;
        }
        final FileAllocation result = allocation.allocate(fileDescriptor(dataChannel), position, length,
                withoutNativeAccess);
        if (result == FileAllocation.FILE_SYSTEM_UNSUPPORTED) {
            guard.hints.setFallocateUnsupported();
        }
        return result;
    }

    /** Native allocation of file space, {@link #allocate(FileDescriptor, long, long, boolean)} */
    @FunctionalInterface
    interface Allocation {
        FileAllocation allocate(FileDescriptor fd, long position, long length, boolean withoutNativeAccess)
                throws IOException;
    }

    /**
     * Allocates the given range of the file natively, so that it reads as zero, extending the file if the range ends
     * beyond it; to be invoked while holding the exclusive lock of the file's lock file. Allocates nothing if
     * successful.
     *
     * @param fd                  the file descriptor, of a file open for writing
     * @param position            the start of the range
     * @param length              the length of the range, positive
     * @param withoutNativeAccess true to allocate also if native access is not enabled, as long as the JVM allows it
     *                            with a warning of its own, false to allocate only if native access is enabled
     * @return {@link FileAllocation#ALLOCATED}, or why the range was not allocated, never
     *         {@link FileAllocation#SKIPPED}
     * @throws IOException if allocating fails other than by the file system not supporting it, for instance if the
     *                     disk is full
     */
    static FileAllocation allocate(final FileDescriptor fd, final long position, final long length,
                                   final boolean withoutNativeAccess) throws IOException {
        final FileAllocation unsupported = AllocationSupport.UNSUPPORTED;
        if (unsupported != null) {
            return unsupported;
        }
        if (!withoutNativeAccess && !AllocationSupport.NATIVE_ACCESS_ENABLED) {
            return FileAllocation.NATIVE_ACCESS_DISABLED;
        }
        final FileAllocator allocator = Allocator.ALLOCATOR;
        if (allocator == null) {
            return Allocator.FAILURE;
        }
        return allocator.allocate(fdNumber(fd), position, length) ? FileAllocation.ALLOCATED :
                FileAllocation.FILE_SYSTEM_UNSUPPORTED;
    }

    private static int fdNumber(final FileDescriptor fd) {
        try {
            return (int) Internals.GET_FD_NUMBER.invokeExact(fd);
        } catch (final Throwable e) {
            throw new IllegalStateException("Failed to get the number of file descriptor " + fd, e);
        }
    }

    /**
     * Returns the native handle of the channel's file: the file descriptor's number on Linux and macOS, the file
     * handle on Windows. Allocates nothing.
     *
     * @param channel the file channel, open
     * @return the native handle
     */
    @SuppressWarnings("unused")//used by the FFM contiguous mappers, in the ffm source set
    static long nativeHandle(final FileChannel channel) {
        final FileDescriptor fd = fileDescriptor(channel);
        if (!OS.WINDOWS) {
            return fdNumber(fd);
        }
        try {
            return (long) Internals.GET_FD_HANDLE.invokeExact(fd);
        } catch (final Throwable e) {
            throw new IllegalStateException("Failed to get the handle of file descriptor " + fd, e);
        }
    }

    private static int protection(final MapMode mode) {
        if (mode == MapMode.READ_ONLY) {
            return MAP_READ_ONLY;
        }
        if (mode == MapMode.READ_WRITE) {
            return MAP_READ_WRITE;
        }
        return MAP_PRIVATE;
    }

    /**
     * Returns the ID of the file of the channel within its file system: the inode number on Linux and macOS, the file
     * index on Windows. The ID is the same for all paths of the file, and kept when the file is moved or renamed within
     * its file system, but a copy of the file, also one restored from a backup, has a new ID. Without the device or
     * volume, which may change across reboots, so that IDs of files in different file systems may be equal.
     * <p>
     * Allocates a file key of the JDK per call, for a check when a file is opened, not on a hot path.
     *
     * @param channel the file channel
     * @return the ID of the file
     * @throws IOException if the file cannot be identified
     */
    public static long fileId(final FileChannel channel) throws IOException {
        final FileDescriptor fd = fileDescriptor(channel);
        try {
            return (long) FileIds.FILE_ID.invokeExact(fd);
        } catch (final IOException | RuntimeException | Error e) {
            throw e;
        } catch (final Throwable e) {
            throw new IllegalStateException("Failed to get the file ID of " + channel, e);
        }
    }

    /**
     * Returns the birth time of the file of the channel, the time it was created, through {@code statx} on 64-bit
     * Linux with Java 22 or later and native access enabled; unknown elsewhere, where file IDs are not reused
     * (Windows, macOS) or cannot be told apart from a reused one (Java before 22, native access not enabled). Unlike the creation time
     * of {@link java.nio.file.attribute.BasicFileAttributes}, never a modification time if the birth time is unknown.
     * <p>
     * Allocates per call, for a check when a file is opened, not on a hot path.
     *
     * @param channel the file channel
     * @return the birth time in nanoseconds since the epoch, or {@link FileIdentity#UNKNOWN_BIRTH_TIME}
     * @throws IOException if reading the status of the file fails
     */
    public static long birthTime(final FileChannel channel) throws IOException {
        final BirthTimeReader reader = BirthTimes.READER;
        return reader == null ? FileIdentity.UNKNOWN_BIRTH_TIME :
                reader.birthTime(fdNumber(fileDescriptor(channel)));
    }

    static FileDescriptor fileDescriptor(final FileChannel channel) {
        try {
            return (FileDescriptor) Internals.GET_FILE_DESCRIPTOR.invokeExact(channel);
        } catch (final Throwable e) {
            throw new IllegalStateException("Failed to get the file descriptor of " + channel, e);
        }
    }

    static Object dispatcher(final FileChannel channel) {
        try {
            return (Object) Internals.GET_DISPATCHER.invokeExact(channel);
        } catch (final Throwable e) {
            throw new IllegalStateException("Failed to get the file dispatcher of " + channel, e);
        }
    }

    /**
     * Tries to lock the whole file without blocking: NO_LOCK if held by another process, else {@link #LOCKED}, or
     * {@link #RET_EX_LOCK} if an exclusive lock was taken instead of a shared one.
     */
    static int lock(final Object dispatcher, final FileDescriptor fd, final boolean shared) throws IOException {
        try {
            return (int) Internals.LOCK.invokeExact(dispatcher, fd, false, 0L, Long.MAX_VALUE, shared);
        } catch (final IOException | RuntimeException | Error e) {
            throw e;
        } catch (final Throwable e) {
            throw new IllegalStateException("Failed to lock file of " + fd, e);
        }
    }

    static void release(final Object dispatcher, final FileDescriptor fd) throws IOException {
        try {
            Internals.RELEASE.invokeExact(dispatcher, fd, 0L, Long.MAX_VALUE);
        } catch (final IOException | RuntimeException | Error e) {
            throw e;
        } catch (final Throwable e) {
            throw new IllegalStateException("Failed to release lock on file of " + fd, e);
        }
    }

    //TODO FFM: map with the public FileChannel.map(mode, position, size, arena) of Java 22 instead of JDK internals
    //through the trusted lookup, unmapping by closing the arena (measure the cost of closing shared arenas)
    private static final class Internals {
        static final MethodHandle GET_FILE_DESCRIPTOR;
        static final MethodHandle GET_DISPATCHER;
        /** (FileChannel, int protection, long position, long length, boolean sync) to address */
        static final MethodHandle MAP;
        /** (long address, long length) */
        static final MethodHandle UNMAP;
        /** (FileChannel, long address, boolean isSync, long index, long length), isSync being for persistent memory */
        static final MethodHandle FORCE;
        static final MethodHandle LOCK;
        static final MethodHandle RELEASE;
        /** (FileDescriptor) to the descriptor's number */
        static final MethodHandle GET_FD_NUMBER;
        /** (FileDescriptor) to the descriptor's handle, on Windows */
        static final MethodHandle GET_FD_HANDLE;
        static {
            try {
                final MethodHandles.Lookup lookup = UnsafeAccess.trustedLookup();
                final Class<?> fileChannelClass = Class.forName("sun.nio.ch.FileChannelImpl");
                final Class<?> dispatcherClass = Class.forName("sun.nio.ch.FileDispatcher");
                GET_FILE_DESCRIPTOR = lookup.unreflectGetter(fileChannelClass.getDeclaredField("fd"))
                        .asType(MethodType.methodType(FileDescriptor.class, FileChannel.class));
                //static since Java 21, an instance field of the channel before
                final Field dispatcherField = fileChannelClass.getDeclaredField("nd");
                final MethodHandle dispatcherGetter = lookup.unreflectGetter(dispatcherField);
                final boolean staticDispatcher = Modifier.isStatic(dispatcherField.getModifiers());
                GET_DISPATCHER = staticDispatcher
                        ? MethodHandles.dropArguments(dispatcherGetter.asType(MethodType.methodType(Object.class)), 0,
                                FileChannel.class)
                        : dispatcherGetter.asType(MethodType.methodType(Object.class, FileChannel.class));
                final MethodType mapType = MethodType.methodType(long.class, FileChannel.class, int.class,
                        long.class, long.class, boolean.class);
                final MethodType unmapType = MethodType.methodType(void.class, long.class, long.class);
                final Method dispatcherMap = dispatcherMap(dispatcherClass);
                if (staticDispatcher && dispatcherMap != null) {
                    //Java 21+: mapping through the file dispatcher, shared by all channels
                    final Object dispatcher = dispatcherGetter.invoke();
                    MAP = MethodHandles.filterArguments(lookup.unreflect(dispatcherMap).bindTo(dispatcher), 0,
                            GET_FILE_DESCRIPTOR).asType(mapType);
                    UNMAP = lookup.unreflect(dispatcherClass.getDeclaredMethod("unmap", long.class, long.class))
                            .bindTo(dispatcher).asType(unmapType);
                } else {
                    //Java 17: mapping through the file channel implementation
                    //noinspection JavaReflectionMemberAccess
                    MAP = lookup.unreflect(fileChannelClass.getDeclaredMethod("map0", int.class, long.class,
                            long.class, boolean.class)).asType(mapType);
                    //noinspection JavaReflectionMemberAccess
                    UNMAP = lookup.unreflect(fileChannelClass.getDeclaredMethod("unmap0", long.class, long.class))
                            .asType(unmapType);
                }
                FORCE = MethodHandles.filterArguments(lookup.findStatic(
                        Class.forName("java.nio.MappedMemoryUtils"), "force", MethodType.methodType(void.class,
                                FileDescriptor.class, long.class, boolean.class, long.class, long.class)),
                        0, GET_FILE_DESCRIPTOR);
                LOCK = lookup.findVirtual(dispatcherClass, "lock", MethodType.methodType(int.class,
                                FileDescriptor.class, boolean.class, long.class, long.class, boolean.class))
                        .asType(MethodType.methodType(int.class, Object.class, FileDescriptor.class, boolean.class,
                                long.class, long.class, boolean.class));
                RELEASE = lookup.findVirtual(dispatcherClass, "release", MethodType.methodType(void.class,
                                FileDescriptor.class, long.class, long.class))
                        .asType(MethodType.methodType(void.class, Object.class, FileDescriptor.class, long.class,
                                long.class));
                GET_FD_NUMBER = lookup.findGetter(FileDescriptor.class, "fd", int.class);
                GET_FD_HANDLE = lookup.findGetter(FileDescriptor.class, "handle", long.class);
            } catch (final Throwable e) {
                throw new IllegalStateException("Failed to access the JDK's file channel internals", e);
            }
        }

        /** Returns the file dispatcher's map method of Java 21 or later, or null on Java 17 */
        private static Method dispatcherMap(final Class<?> dispatcherClass) {
            try {
                return dispatcherClass.getDeclaredMethod("map", FileDescriptor.class, int.class, long.class,
                        long.class, boolean.class);
            } catch (final NoSuchMethodException e) {
                return null;
            }
        }
    }

    /** The file ID from the JDK's file key, apart from the other internals, as it is only needed to open queues */
    private static final class FileIds {
        /** (FileDescriptor) to the file ID, through a new file key */
        static final MethodHandle FILE_ID;
        static {
            try {
                final MethodHandles.Lookup lookup = UnsafeAccess.trustedLookup();
                final Class<?> fileKeyClass = Class.forName("sun.nio.ch.FileKey");
                final MethodHandle create = lookup.findStatic(fileKeyClass, "create",
                        MethodType.methodType(fileKeyClass, FileDescriptor.class));
                final MethodHandle idOfKey;
                if (hasInode(fileKeyClass)) {
                    //Linux and macOS
                    idOfKey = lookup.findGetter(fileKeyClass, "st_ino", long.class);
                } else {
                    //Windows: the two halves of the file index
                    final MethodHandle high = longGetter(lookup, fileKeyClass, "nFileIndexHigh");
                    final MethodHandle low = longGetter(lookup, fileKeyClass, "nFileIndexLow");
                    final MethodHandle fileIndex = MethodHandles.filterArguments(
                            MethodHandles.lookup().findStatic(FileIds.class, "fileIndex",
                                    MethodType.methodType(long.class, long.class, long.class)), 0, high, low);
                    idOfKey = MethodHandles.permuteArguments(fileIndex,
                            MethodType.methodType(long.class, fileKeyClass), 0, 0);
                }
                FILE_ID = MethodHandles.filterReturnValue(create, idOfKey);
            } catch (final Throwable e) {
                throw new IllegalStateException("Failed to access the JDK's file key", e);
            }
        }

        /** True for the file key of Linux and macOS, holding device and inode */
        private static boolean hasInode(final Class<?> fileKeyClass) {
            try {
                fileKeyClass.getDeclaredField("st_ino");
                return true;
            } catch (final NoSuchFieldException e) {
                return false;
            }
        }

        /**
         * Returns a getter of the field as a long: the fields of the Windows file key are long before Java 25, int from
         * Java 25 on, an int widened with its sign, which the file index masks off
         */
        private static MethodHandle longGetter(final MethodHandles.Lookup lookup,
                                               final Class<?> fileKeyClass,
                                               final String name) throws ReflectiveOperationException {
            final Class<?> type = fileKeyClass.getDeclaredField(name).getType();
            return lookup.findGetter(fileKeyClass, name, type)
                    .asType(MethodType.methodType(long.class, fileKeyClass));
        }

        /** The file index of Windows from its high and low halves, each an unsigned 32-bit value */
        private static long fileIndex(final long high, final long low) {
            return high << 32 | low & 0xffffffffL;
        }
    }

    /** Whether native calls are possible at all, initialised on the first allocation or birth time */
    private static final class AllocationSupport {
        /** Why native allocation is not possible, whatever the mode, or null if it may be */
        static final FileAllocation UNSUPPORTED = !NativeSupport.FFM_JDK ? FileAllocation.JDK_UNSUPPORTED
                : OS.LINUX ? null : FileAllocation.PLATFORM_UNSUPPORTED;
        static final boolean NATIVE_ACCESS_ENABLED = UNSUPPORTED == null && NativeSupport.nativeAccessEnabled();
    }

    /** The native birth time reader, initialised when first needed only, if native access is enabled */
    private static final class BirthTimes {
        static final String FFM_BIRTH_TIME_READER = "org.tools4j.mmap.core.internal.FfmBirthTimeReader";
        /** The reader, or null if birth times cannot be read */
        static final BirthTimeReader READER = create();

        private static BirthTimeReader create() {
            if (AllocationSupport.UNSUPPORTED != null || !AllocationSupport.NATIVE_ACCESS_ENABLED) {
                return null;
            }
            try {
                return Class.forName(FFM_BIRTH_TIME_READER).asSubclass(BirthTimeReader.class)
                        .getDeclaredConstructor().newInstance();
            } catch (final ClassNotFoundException e) {
                return null;//mmap-core built with Java 21 or earlier
            } catch (final InvocationTargetException e) {
                if (e.getCause() instanceof UnsupportedOperationException) {
                    return null;//not 64-bit, or statx not found
                }
                throw new IllegalStateException("Failed to create " + FFM_BIRTH_TIME_READER, e.getCause());
            } catch (final ReflectiveOperationException e) {
                throw new IllegalStateException("Failed to create " + FFM_BIRTH_TIME_READER, e);
            }
        }
    }

    /**
     * The native allocator, initialised when first needed only, as creating it is a restricted operation for which the
     * JVM warns unless native access is enabled
     */
    private static final class Allocator {
        static final String FFM_FILE_ALLOCATOR = "org.tools4j.mmap.core.internal.FfmFileAllocator";
        /** The allocator, or null if it cannot be created */
        static final FileAllocator ALLOCATOR;
        /** Why the allocator cannot be created, or null if it was */
        static final FileAllocation FAILURE;
        static {
            FileAllocator allocator = null;
            FileAllocation failure = null;
            try {
                allocator = Class.forName(FFM_FILE_ALLOCATOR).asSubclass(FileAllocator.class)
                        .getDeclaredConstructor().newInstance();
            } catch (final ClassNotFoundException e) {
                failure = FileAllocation.JDK_UNSUPPORTED;//mmap-core built with Java 21 or earlier
            } catch (final InvocationTargetException e) {
                if (e.getCause() instanceof IllegalCallerException) {
                    failure = FileAllocation.NATIVE_ACCESS_DENIED;
                } else if (e.getCause() instanceof UnsupportedOperationException) {
                    failure = FileAllocation.PLATFORM_UNSUPPORTED;//not 64-bit, or fallocate not found
                } else {
                    throw new IllegalStateException("Failed to create " + FFM_FILE_ALLOCATOR, e.getCause());
                }
            } catch (final ReflectiveOperationException e) {
                throw new IllegalStateException("Failed to create " + FFM_FILE_ALLOCATOR, e);
            }
            ALLOCATOR = allocator;
            FAILURE = failure;
        }
    }
}
