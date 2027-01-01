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
package org.tools4j.mmap.mapping.unsafe;

import org.tools4j.mmap.core.base.Closeable;
import org.tools4j.mmap.core.unsafe.Unsafe;
import org.tools4j.mmap.mapping.api.AccessMode;

import java.io.File;
import java.io.UncheckedIOException;

import static org.tools4j.mmap.mapping.api.NullValues.NULL_POSITION;

/**
 * Maps a file to specified position and length.
 * Various implementations may work with single of multiple files
 * for reading and writing mapping mode.
 */
@Unsafe
public interface FileMapper extends Closeable {
    /**
     * Returns the file access mode used by this file mapper.
     *
     * @return the file access mode used by this file mapper
     */
    AccessMode accessMode();

    /**
     * Returns the file mapped, or the base file of rolling files, all of which are in its directory. The file may not
     * exist yet, nor its directory.
     *
     * @return the file, or the base file of rolling files
     */
    File file();

    /**
     * Map memory region at absolute position with given length to memory address.
     *
     * @param position absolute position, a multiple of
     *                 {@link org.tools4j.mmap.mapping.impl.Constants#REGION_SIZE_GRANULARITY REGION_SIZE_GRANULARITY}
     * @param length region length
     * @param mode     whether the file may be created or extended, and whether the pages are pre-touched;
     *                 read-only mappers map only what exists, and pre-touch only through {@code madvise}
     * @return positive value if address has been mapped, or {@code NULL_ADDRESS} if the region is not available yet,
     *         for instance because a read-only file does not exist or is not long enough yet, or because the region
     *         does not exist yet and the mode is {@link MappingMode#MAP_IF_EXISTS}
     * @throws IllegalArgumentException if the region exceeds the {@link #mappingLimit() mapping limit} unless the mode
     *                                  is {@link MappingMode#MAP_IF_EXISTS}, or if the length is invalid for this
     *                                  mapper
     * @throws IllegalStateException if this mapper is closed, or if the file cannot be opened or extended
     * @throws UncheckedIOException if creating, opening, initialising, extending or mapping the file fails
     *                                      with an I/O error
     */
    long map(long position, long length, MappingMode mode);

    /**
     * Returns the mapping limit, the maximum end position (exclusive) of any mapping:
     * {@link #map(long, long, MappingMode) mapping} a region whose position plus length exceeds this limit is illegal,
     * or yields {@code NULL_ADDRESS} with {@link MappingMode#MAP_IF_EXISTS}.
     *
     * @return the mapping limit, or {@link Long#MAX_VALUE} if mapping positions are not limited
     */
    long mappingLimit();

    /**
     * Returns whether a mapping of the last region of a file may continue with the next file, a rolling mapper
     * mirror mapping the region together with the first region of the next file, see
     * {@link org.tools4j.mmap.mapping.config.MirrorMappingMode}.
     *
     * @return true if mappings continue across files, false if a mapping lies within one file
     */
    default boolean continuousAcrossFiles() {
        return false;
    }

    /**
     * Unmaps previously mapped address of the region starting at absolute position with length.
     *
     * @param position absolute position
     * @param address  previously mapped address
     * @param length   region length
     * @throws IllegalArgumentException if the length is invalid for this mapper
     * @throws IllegalStateException if this mapper is closed
     * @throws UncheckedIOException if unmapping fails with an I/O error
     */
    void unmap(long position, long address, long length);

    /**
     * Writes the modified pages in the given range of a mapping of this mapper to the storage device, and waits until
     * they are written, through {@link org.tools4j.mmap.core.unsafe.FileMappings#sync(java.nio.channels.FileChannel,
     * long, long) FileMappings.sync(..)};
     * does nothing for read-only mappers, whose mappings have no modified pages.
     * The same thread safety applies as to {@link #map(long, long, MappingMode) map}.
     *
     * @param position the position of the mapping, as passed to {@link #map(long, long, MappingMode) map}, identifying
     *                 the file of a rolling mapper
     * @param address  the address of the mapping, as returned by {@link #map(long, long, MappingMode) map}
     * @param offset   the offset of the range in the mapping
     * @param length   the length of the range, not beyond the end of the mapping
     * @throws IllegalStateException if this mapper is closed
     * @throws UncheckedIOException if writing fails with an I/O error
     */
    void sync(long position, long address, int offset, int length);

    /**
     * Returns the number of syncs of the mapped files completed so far in this JVM, through any mapper of the files,
     * for instance to touch pages again, which syncing write-protects; only meaningful as a change. Counted through
     * the {@linkplain org.tools4j.mmap.core.internal.LockFile#syncCount() lock file}, so zero for files without one and
     * in read-only mode, and syncs of other processes are not seen. Thread-safe.
     *
     * @return the number of syncs completed
     */
    long syncCount();

    /**
     * Returns the position to continue syncing at after a region at the given position that does not exist: the start
     * of the next file of a rolling mapper if the file of the position exists, the region lying beyond its end, and
     * {@link org.tools4j.mmap.mapping.api.NullValues#NULL_POSITION NULL_POSITION} otherwise, nothing existing beyond the
     * end of a file that does not roll, and syncing ending at a missing rolling file. Never creates a file.
     *
     * @param position the position of the region that does not exist
     * @return the start position of the next file, or {@code NULL_POSITION} if there is nothing to continue syncing at
     * @throws IllegalStateException if this mapper is closed
     */
    default long nextFilePosition(final long position) {
        return NULL_POSITION;
    }

    /**
     * Returns whether this file mapper is closed.
     *
     * @return true if this file mapper is closed
     */
    boolean isClosed();

    /**
     * Closes this file mapper and all underlying resources.
     */
    @Override
    void close();
}
