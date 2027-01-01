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


import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileChannel.MapMode;
import org.tools4j.mmap.core.platform.OS;

/**
 * Contiguous mappings: segments of equal length, ranges of files or anonymous memory, mapped one after the other into
 * one range of memory, so that an access running over the end of a segment continues in the next one. A file range
 * mapped twice in a row is a mirror: the bytes at the same offset in both segments are the same memory.
 * <p>
 * Through FFM on Java 22 or later, on 64-bit Linux, macOS and Windows (10 1803 or later): a range of address space is
 * reserved, and each segment mapped over its part of it. Supported only if {@link #support(boolean)} says so; mapping
 * when unsupported throws an {@link UnsupportedOperationException}.
 * <p>
 * Mapping files and unmapping allocate nothing if successful; mapping anonymous memory allocates a little per call for
 * the native calls on Linux and macOS, as it is done once per buffer. Mappings are counted in {@link FileMappings#mappedBytes()} and
 * {@link FileMappings#mappingCount()}, one per contiguous mapping.
 */
@Unsafe
public enum ContiguousMappings {
    ;

    /**
     * Returns the granularity of segment positions and lengths: the OS page size, 64 KB on Windows.
     *
     * @return the granularity in bytes, a power of two
     * @throws UnsupportedOperationException if contiguous mappings are not supported
     */
    public static int granularity() {
        return mapper().granularity();
    }

    /**
     * Returns whether contiguous mappings are supported.
     *
     * @param withoutNativeAccess true if mapping is also wanted when native access is not enabled, as long as the JVM
     *                            allows it with a warning of its own, false if only with native access enabled
     * @return {@link ContiguousMappingSupport#SUPPORTED}, or why contiguous mappings are not supported
     */
    public static ContiguousMappingSupport support(final boolean withoutNativeAccess) {
        final ContiguousMappingSupport unsupported = Support.UNSUPPORTED;
        if (unsupported != null) {
            return unsupported;
        }
        if (!withoutNativeAccess && !Support.NATIVE_ACCESS_ENABLED) {
            return ContiguousMappingSupport.NATIVE_ACCESS_DISABLED;
        }
        return Mapper.MAPPER == null ? Mapper.FAILURE : ContiguousMappingSupport.SUPPORTED;
    }

    /**
     * Maps the given ranges of the given files one after the other into one range of memory, aligned to the given
     * alignment. The ranges must lie within their files, accessing a range beyond the end of its file crashes the JVM
     * or raises a {@code SIGBUS}.
     *
     * @param channels      the channels of the files, open for reading, and for writing if the mode is read-write;
     *                      the same channel may occur several times
     * @param positions     the positions of the ranges in the files, multiples of the alignment
     * @param count         the number of segments, at most the length of both arrays
     * @param segmentLength the length of each range, a positive multiple of the alignment
     * @param mode          {@link MapMode#READ_ONLY} or {@link MapMode#READ_WRITE}
     * @param alignment     the alignment of positions, length and mapping, a power of two and a multiple of
     *                      {@link #granularity()}, the huge page size for files on hugetlbfs; only the granularity on
     *                      Windows
     * @return the address of the mapping, a multiple of the alignment
     * @throws IllegalArgumentException      if an argument is invalid
     * @throws UnsupportedOperationException if contiguous mappings are not supported
     * @throws UncheckedIOException          if mapping fails, leaving nothing mapped
     */
    public static long map(final FileChannel[] channels, final long[] positions, final int count,
                           final long segmentLength, final MapMode mode, final long alignment) {
        final ContiguousMapper mapper = mapper();
        final int granularity = mapper.granularity();
        validateSegments(count, segmentLength, alignment, granularity);
        if (count > channels.length || count > positions.length) {
            throw new IllegalArgumentException("Count " + count + " exceeds " + channels.length + " channels or " +
                    positions.length + " positions");
        }
        for (int i = 0; i < count; i++) {
            if (positions[i] < 0 || (positions[i] & (alignment - 1)) != 0) {
                throw new IllegalArgumentException("Position " + positions[i] + " is not a non-negative multiple " +
                        "of the alignment " + alignment);
            }
        }
        if (alignment > granularity && OS.WINDOWS) {
            throw new IllegalArgumentException("Alignment " + alignment + " exceeds the granularity " + granularity +
                    " on Windows");
        }
        if (mode != MapMode.READ_ONLY && mode != MapMode.READ_WRITE) {
            throw new IllegalArgumentException("Mode must be READ_ONLY or READ_WRITE: " + mode);
        }
        final long address;
        try {
            address = mapper.map(channels, positions, count, segmentLength, mode == MapMode.READ_WRITE, alignment);
        } catch (final IOException e) {
            throw new UncheckedIOException("Failed to map " + count + " segments of " + segmentLength + " bytes " +
                    "contiguously", e);
        }
        FileMappings.countMapped(count * segmentLength);
        return address;
    }

    /**
     * Maps memory of the given length, zero-filled, the given number of times one after the other into one range of
     * memory, readable and writable: a mirror of the memory, the bytes at the same offset in each copy being the same
     * memory.
     *
     * @param segmentLength the length of the memory, a positive multiple of the alignment
     * @param copies        the number of times it is mapped, positive
     * @param alignment     the alignment of length and mapping, a power of two and a multiple of
     *                      {@link #granularity()}; a larger one means huge pages of that size, on Linux only
     * @return the address of the mapping, a multiple of the alignment
     * @throws IllegalArgumentException      if an argument is invalid
     * @throws UnsupportedOperationException if contiguous mappings are not supported
     * @throws UncheckedIOException          if mapping fails, leaving nothing mapped, for instance if no huge pages are
     *                                       available
     */
    public static long mapAnonymous(final long segmentLength, final int copies, final long alignment) {
        final ContiguousMapper mapper = mapper();
        final int granularity = mapper.granularity();
        validateSegments(copies, segmentLength, alignment, granularity);
        if (alignment > granularity && !OS.LINUX) {
            throw new IllegalArgumentException("Huge pages need Linux, alignment " + alignment + " exceeds the " +
                    "granularity " + granularity);
        }
        final long address;
        try {
            address = mapper.mapAnonymous(segmentLength, copies, alignment);
        } catch (final IOException e) {
            throw new UncheckedIOException("Failed to map " + copies + " copies of " + segmentLength + " bytes " +
                    "contiguously", e);
        }
        FileMappings.countMapped(copies * segmentLength);
        return address;
    }

    /**
     * Unmaps a contiguous mapping. Allocates nothing if successful.
     *
     * @param address       the address of the mapping, as returned by mapping it
     * @param segmentLength the length of each segment, as passed to mapping it
     * @param count         the number of segments, as passed to mapping it
     * @throws UncheckedIOException if unmapping fails
     */
    public static void unmap(final long address, final long segmentLength, final int count) {
        try {
            mapper().unmap(address, segmentLength, count);
        } catch (final IOException e) {
            throw new UncheckedIOException("Failed to unmap " + count + " segments of " + segmentLength + " bytes " +
                    "at address " + address, e);
        }
        FileMappings.countUnmapped(count * segmentLength);
    }

    private static void validateSegments(final int count, final long segmentLength, final long alignment,
                                         final int granularity) {
        if (alignment < granularity || (alignment & (alignment - 1)) != 0) {
            throw new IllegalArgumentException("Alignment " + alignment + " is not a power of two of at least " +
                    granularity);
        }
        if (count < 1) {
            throw new IllegalArgumentException("Count " + count + " is not positive");
        }
        if (segmentLength <= 0 || (segmentLength & (alignment - 1)) != 0) {
            throw new IllegalArgumentException("Segment length " + segmentLength + " is not a positive multiple of " +
                    "the alignment " + alignment);
        }
        if (segmentLength > Long.MAX_VALUE / count) {
            throw new IllegalArgumentException(count + " segments of " + segmentLength + " bytes are too long");
        }
    }

    private static ContiguousMapper mapper() {
        final ContiguousMappingSupport support = support(true);
        if (support != ContiguousMappingSupport.SUPPORTED) {
            throw new UnsupportedOperationException(support.description());
        }
        return Mapper.MAPPER;
    }

    /** Whether contiguous mappings are possible at all, initialised on first use */
    private static final class Support {
        /** Why contiguous mappings are not possible, whatever the mode, or null if they may be */
        static final ContiguousMappingSupport UNSUPPORTED = !NativeSupport.FFM_JDK
                ? ContiguousMappingSupport.JDK_UNSUPPORTED
                : OS.LINUX || OS.MAC || OS.WINDOWS ? null : ContiguousMappingSupport.PLATFORM_UNSUPPORTED;
        static final boolean NATIVE_ACCESS_ENABLED = UNSUPPORTED == null && NativeSupport.nativeAccessEnabled();
    }

    /**
     * The native mapper, initialised when first needed only, as creating it is a restricted operation for which the
     * JVM warns unless native access is enabled
     */
    private static final class Mapper {
        static final String FFM_POSIX_CONTIGUOUS_MAPPER = "org.tools4j.mmap.core.unsafe.FfmPosixContiguousMapper";
        static final String FFM_WINDOWS_CONTIGUOUS_MAPPER =
                "org.tools4j.mmap.core.unsafe.FfmWindowsContiguousMapper";
        /** The mapper, or null if it cannot be created */
        static final ContiguousMapper MAPPER;
        /** Why the mapper cannot be created, or null if it was */
        static final ContiguousMappingSupport FAILURE;
        static {
            ContiguousMapper mapper = null;
            ContiguousMappingSupport failure = null;
            final String className = OS.WINDOWS ? FFM_WINDOWS_CONTIGUOUS_MAPPER : FFM_POSIX_CONTIGUOUS_MAPPER;
            try {
                mapper = Class.forName(className).asSubclass(ContiguousMapper.class)
                        .getDeclaredConstructor().newInstance();
            } catch (final ClassNotFoundException e) {
                failure = ContiguousMappingSupport.JDK_UNSUPPORTED;//mmap-core built with Java 21 or earlier
            } catch (final InvocationTargetException e) {
                if (e.getCause() instanceof IllegalCallerException) {
                    failure = ContiguousMappingSupport.NATIVE_ACCESS_DENIED;
                } else if (e.getCause() instanceof UnsupportedOperationException) {
                    failure = ContiguousMappingSupport.PLATFORM_UNSUPPORTED;//not 64-bit, or a function not found
                } else {
                    throw new IllegalStateException("Failed to create " + className, e.getCause());
                }
            } catch (final ReflectiveOperationException e) {
                throw new IllegalStateException("Failed to create " + className, e);
            }
            MAPPER = mapper;
            FAILURE = failure;
        }
    }
}
