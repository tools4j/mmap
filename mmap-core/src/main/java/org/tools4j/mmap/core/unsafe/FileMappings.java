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
package org.tools4j.mmap.core.unsafe;

import java.io.FileDescriptor;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.nio.channels.FileChannel;
import java.nio.channels.FileChannel.MapMode;
import java.util.concurrent.atomic.AtomicLongArray;

import static org.tools4j.mmap.core.platform.CacheLines.CACHE_LINE_LENGTH;

/**
 * Maps, unmaps and syncs ranges of files without allocating, through the JDK's internal file channel implementation
 * and its file dispatcher, see {@link FileChannelInternals}: mapping goes through the file dispatcher on Java 21 or
 * later, and through the file channel implementation on Java 17, syncing through the internals behind
 * {@link java.nio.MappedByteBuffer#force(int, int) MappedByteBuffer.force(..)}. The file mappers pass the same length to
 * unmap as to map. The bytes currently mapped and the number of mappings are counted, for {@link #mappedBytes()} and
 * {@link #mappingCount()}, including {@link ContiguousMappings}.
 */
@Unsafe
public enum FileMappings {
    ;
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
     * Windows. The range may start and end anywhere in the mapping, it is extended to whole pages. Allocates nothing
     * if successful.
     *
     * @param fileChannel the channel of the mapped file, needed on Windows only
     * @param address     the address of the range, in a mapping of the file mapped through
     *                    {@link #map(FileChannel, MapMode, long, long)}
     * @param length      the length of the range, not beyond the end of the mapping
     * @throws UncheckedIOException if writing fails with an I/O error, for instance if the disk is full
     */
    public static void sync(final FileChannel fileChannel, final long address, final long length) {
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

    //TODO FFM: map with the public FileChannel.map(mode, position, size, arena) of Java 22 instead of JDK internals
    //through the trusted lookup, unmapping by closing the arena (measure the cost of closing shared arenas)
    private static final class Internals {
        /** (FileChannel, int protection, long position, long length, boolean sync) to address */
        static final MethodHandle MAP;
        /** (long address, long length) */
        static final MethodHandle UNMAP;
        /** (FileChannel, long address, boolean isSync, long index, long length), isSync being for persistent memory */
        static final MethodHandle FORCE;
        static {
            try {
                final MethodHandles.Lookup lookup = UnsafeAccess.trustedLookup();
                final Class<?> fileChannelClass = FileChannelInternals.FILE_CHANNEL_CLASS;
                final Class<?> dispatcherClass = FileChannelInternals.DISPATCHER_CLASS;
                final MethodType mapType = MethodType.methodType(long.class, FileChannel.class, int.class,
                        long.class, long.class, boolean.class);
                final MethodType unmapType = MethodType.methodType(void.class, long.class, long.class);
                final Method dispatcherMap = dispatcherMap(dispatcherClass);
                if (FileChannelInternals.STATIC_DISPATCHER && dispatcherMap != null) {
                    //Java 21+: mapping through the file dispatcher, shared by all channels
                    final Object dispatcher = FileChannelInternals.staticDispatcher();
                    MAP = MethodHandles.filterArguments(lookup.unreflect(dispatcherMap).bindTo(dispatcher), 0,
                            FileChannelInternals.GET_FILE_DESCRIPTOR).asType(mapType);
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
                        0, FileChannelInternals.GET_FILE_DESCRIPTOR);
            } catch (final Throwable e) {
                throw new IllegalStateException("Failed to access the JDK's file mapping internals", e);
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
}
