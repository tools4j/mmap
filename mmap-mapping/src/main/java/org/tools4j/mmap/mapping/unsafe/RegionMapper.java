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
package org.tools4j.mmap.mapping.unsafe;

import org.tools4j.mmap.core.base.Closeable;
import org.tools4j.mmap.core.base.OverrideAll;
import org.tools4j.mmap.core.unsafe.Unsafe;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.Mapping;
import org.tools4j.mmap.mapping.api.RegionMetrics;

import java.io.UncheckedIOException;

import static org.tools4j.mmap.core.internal.Validations.validateNotClosed;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateAddress;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateRegionPosition;

/**
 * Low level API to map regions with implementation dependant optimisations such as unmapping, caching and pre-mapping
 * of regions. All regions have the same {@linkplain RegionMetrics#regionSize() size}, and are mapped with the
 * {@linkplain RegionMetrics#mappingSize() mapping size}, the region size plus the
 * {@linkplain RegionMetrics#overlapSize() overlap size}.
 * <p>
 * <br>
 * Applications should not use this class directly and instead use any of the {@link Mapping} implementations.
 * <p>
 * <br>
 * <b>Important notes:</b><ul>
 *     <li>A region is mapped through {@link #map(long, MappingMode)}, which returns the mapped memory address</li>
 *     <li>A mapped address is only valid until the next map invocation is made; after that continuing to use the
 *         address may result in a JVM crash.
 *     </li>
 *     <li>All mapped regions are closed through {@link #close()} and continuing to use any mapped address thereafter
 *         may result in a JVM crash.
 *     </li>
 * </ul>
 */
@Unsafe
@OverrideAll
public interface RegionMapper extends Closeable {
    AccessMode accessMode();

    /**
     * Returns the region metrics with the region size and overlap size the regions are mapped with.
     *
     * @return the region metrics of this mapper
     */
    RegionMetrics regionMetrics();

    /**
     * Attempts to map the region at the specified position with its {@linkplain RegionMetrics#mappingSize()
     * mapping size} and the given mode, and returns the address at which the region was mapped.
     *
     * @param position      the requested position, a non-negative value and a multiple of region size
     * @param mode          whether the file may be created or extended, and whether the pages are pre-touched;
     *                      read-only mappers map only what exists, and pre-touch only through {@code madvise}
     * @return  the address at which the region was mapped, or {@code NULL_ADDRESS} if the region is not available yet,
     *          for instance because the file to map does not exist yet, or because the region does not exist yet and
     *          the mode is {@link MappingMode#MAP_IF_EXISTS}
     * @throws IllegalArgumentException if position is negative or not a multiple of region size
     * @throws IllegalStateException if this mapper is closed, or if mapping fails, see
     *                               {@link FileMapper#map(long, int, MappingMode)}
     * @throws UncheckedIOException if mapping fails with an I/O error
     * @see #regionMetrics()
     */
    default long map(final long position, final MappingMode mode) {
        final RegionMetrics metrics = regionMetrics();
        validateRegionPosition(position, metrics.regionSize());
        validateNotClosed(this);
        return mapInternal(position, metrics.mappingSize(), mode);
    }

    long mapInternal(long position, int mappingSize, MappingMode mode);

    /**
     * Unmaps previously mapped address of the region starting at absolute position, mapped with its
     * {@linkplain RegionMetrics#mappingSize() mapping size}.
     *
     * @param position absolute position
     * @param address  previously mapped address
     */
    default void unmap(final long position, final long address) {
        final RegionMetrics metrics = regionMetrics();
        validateRegionPosition(position, metrics.regionSize());
        validateAddress(address);
        validateNotClosed(this);
        unmapInternal(position, address, metrics.mappingSize());
    }

    void unmapInternal(long position, long address, int mappingSize);

    /**
     * Writes the modified pages in the given range of a region mapped by this mapper to the storage device, and waits
     * until they are written, through the given mapping of the region, see
     * {@link FileMapper#sync(long, long, int, int)}.
     *
     * @param regionPosition the position of the region, as passed to {@link #map(long, MappingMode) map}
     * @param regionAddress  the address of the region's mapping, as returned by {@link #map(long, MappingMode) map}
     * @param offset         the offset of the range in the region's mapping
     * @param length         the length of the range, not beyond the end of the region's mapping
     * @throws IllegalStateException if this mapper is closed
     * @throws UncheckedIOException if writing fails with an I/O error
     */
    void sync(long regionPosition, long regionAddress, int offset, int length);

    /**
     * Writes the modified pages in the given range of the region at the given position to the storage device, and
     * waits until they are written, whether or not the caller has the region mapped, see
     * {@link #sync(long, long, int, int)}: through the mapping of a cache of
     * this mapper if it holds the region, else through a temporary mapping of the file that no cache sees; does nothing
     * if the region does not exist.
     * <p>
     * Returns the position to continue syncing at: the next region's if the region exists, else the one of
     * {@link FileMapper#nextFilePosition(long)}, the start of the next rolling file if the region lies beyond the end
     * of an existing rolling file, or {@link org.tools4j.mmap.mapping.api.NullValues#NULL_POSITION NULL_POSITION} if
     * syncing ends, the region lying beyond the end of a file that does not roll, or in a missing rolling file. The
     * returned position is negative if it overflows.
     *
     * @param position the position of the region, a multiple of the region size
     * @param offset   the offset of the range in the region
     * @param length   the length of the range, not beyond the end of the region's mapping
     * @return the position to continue syncing at, a region position, or a negative value if syncing ends
     * @throws IllegalStateException if this mapper is closed
     * @throws UncheckedIOException if mapping or writing fails with an I/O error
     */
    long syncRegion(long position, int offset, int length);

    boolean isMappedInCache(long position);

    /**
     * Returns the cursor through which the mapping using this mapper publishes its region and position for touching
     * ahead of it, or null if this mapper does not touch ahead.
     *
     * @return the touch-ahead cursor, or null
     */
    default TouchAheadCursor touchAheadCursor() {
        return null;
    }

    /**
     * Returns whether this mapper is closed.
     *
     * @return true if this mapper is closed
     */
    @Override
    boolean isClosed();

    /**
     * Closes this region mapper and issued mapping.
     */
    @Override
    void close();
}
