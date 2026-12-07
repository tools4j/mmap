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
package org.tools4j.mmap.mapping.api;

import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;

/**
 * A {@link Mapping} giving read and write access to the file data through a {@link MutableMemoryBuffer}.
 * <p>
 * The {@link Mapping} documentation provides an overview of the different mapping types.
 *
 * @see FixedMutableMapping
 * @see DynamicMutableMapping
 */
public interface MutableMapping extends Mapping {
    /**
     * Returns the buffer to access the mapped data, as described in {@link Mapping#buffer()}, also for writing.
     * <p>
     * Writes throw {@link java.nio.ReadOnlyBufferException} if the {@linkplain #accessMode() access mode} is
     * {@link AccessMode#READ_ONLY READ_ONLY}, which is never the case for mutable mappings created through
     * {@link Mappings} or acquired from a {@link MutableMappingPool}.
     *
     * @return the buffer to read and write mapping data
     */
    @Override
    MutableMemoryBuffer buffer();

    /**
     * Writes the modified pages of the {@linkplain #buffer() buffer} to the storage device, and waits until they are
     * written, so that the data written to the buffer survives a crash of the operating system or a power loss, and
     * not only a crash of the JVM. Whole pages are written, including bytes before and after the buffer in its first
     * and last page. Does nothing if this mapping is not mapped, or if its access mode is
     * {@link AccessMode#READ_ONLY READ_ONLY}. Allocates nothing if successful.
     * <p>
     * Uses {@code msync} on Linux and macOS, and {@code FlushViewOfFile} followed by {@code FlushFileBuffers} on
     * Windows. On macOS, {@code msync} does not flush the drive's write cache, so recently synced data may still be
     * lost on a power loss. Syncing takes
     * milliseconds rather than microseconds, depending on the storage device and the number of modified pages.
     *
     * @throws IllegalStateException if this mapping is closed
     * @throws java.io.UncheckedIOException if writing fails with an I/O error, for instance if the disk is full
     */
    void sync();

    /**
     * Writes the modified pages from the given file position to the end to the storage device, and waits until they are
     * written, as described in {@link #sync(long, long)}: to the end of the positions a fixed mapping maps, and for a
     * dynamic mapping to the end of the file, or of the last of its rolling files; {@code sync(0)} syncs the whole file
     * of a dynamic mapping, unless earlier rolling files were deleted, as syncing ends at a missing rolling file.
     *
     * @param position the file position to sync from
     * @throws IndexOutOfBoundsException if the position is not within the mapped positions of a fixed mapping, or its
     *                                   end
     * @throws IllegalArgumentException if the position of a dynamic mapping is negative
     * @throws IllegalStateException if this mapping is closed
     * @throws java.io.UncheckedIOException if mapping or writing fails with an I/O error, for instance if the disk is
     *                                      full
     */
    void sync(long position);

    /**
     * Writes the modified pages of the given range of file positions to the storage device, and waits until they are
     * written, as described in {@link #sync()}.
     * <p>
     * A fixed mapping syncs a range within the positions it maps. A dynamic mapping syncs any range of the file,
     * whatever position it is at, which it keeps: a range within its current region and its overlap entirely through
     * its own mapping, else region by region, its current region through its own mapping, other regions through cached
     * mappings where its caches hold them, and through temporary mappings otherwise, which no cache sees. It creates
     * nothing: syncing ends at the end of the file, or at a missing rolling file, and continues after the end of an
     * existing rolling file at the start of the next one.
     * <p>
     * On Windows, it is not verified yet that syncing through another mapping of a region than the one modifying it
     * writes the modified pages while that mapping is still mapped, for instance by another mapping of the file.
     *
     * @param position the file position of the range
     * @param length   the length of the range, not negative
     * @throws IndexOutOfBoundsException if the range is not within the mapped positions of a fixed mapping
     * @throws IllegalArgumentException if the position or length of a dynamic mapping is negative
     * @throws IllegalStateException if this mapping is closed
     * @throws java.io.UncheckedIOException if mapping or writing fails with an I/O error, for instance if the disk is
     *                                      full
     */
    void sync(long position, long length);
}
