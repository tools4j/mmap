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
import java.nio.channels.FileChannel;

/**
 * Maps segments of equal length contiguously into one range of memory, implemented through FFM on Java 22 or later:
 * {@code FfmPosixContiguousMapper} on Linux and macOS, {@code FfmWindowsContiguousMapper} on Windows, loaded by name
 * by {@link ContiguousMappings}. Arguments are validated by the caller.
 */
@Unsafe
interface ContiguousMapper {
    /**
     * Returns the granularity of segment positions and lengths: the page size, 64 KB on Windows.
     *
     * @return the granularity in bytes, a power of two
     */
    int granularity();

    /**
     * Maps the given ranges of the given files one after the other into one range of memory.
     *
     * @param channels      the channels of the files, open for reading, and for writing if writable
     * @param positions     the positions of the ranges in the files, multiples of the alignment
     * @param count         the number of segments, positive
     * @param segmentLength the length of each range, a multiple of the alignment
     * @param writable      true to map for reading and writing, false for reading only
     * @param alignment     the alignment of the mapping
     * @return the address of the mapping, aligned
     * @throws IOException if mapping fails, leaving nothing mapped
     */
    long map(FileChannel[] channels, long[] positions, int count, long segmentLength, boolean writable,
             long alignment) throws IOException;

    /**
     * Maps memory of the given length, zero-filled, the given number of times one after the other into one range of
     * memory, readable and writable.
     *
     * @param segmentLength the length of the memory, a multiple of the alignment
     * @param count         the number of times it is mapped, positive
     * @param alignment     the alignment of the mapping
     * @return the address of the mapping, aligned
     * @throws IOException if mapping fails, leaving nothing mapped
     */
    long mapAnonymous(long segmentLength, int count, long alignment) throws IOException;

    /**
     * Unmaps a range mapped by this mapper.
     *
     * @param address       the address of the mapping
     * @param segmentLength the length of each segment
     * @param count         the number of segments
     * @throws IOException if unmapping fails
     */
    void unmap(long address, long segmentLength, int count) throws IOException;
}
