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


/**
 * Region metrics define the geometry of the regions a file is mapped in, and operations for file positions related to
 * the region size. It provides methods to calculate region start position, offset from the region start and logical
 * region index.
 * <p>
 * With {@linkplain #overlapSize() overlap}, every region is mapped together with the next one, so that a region's size
 * of contiguous bytes is accessible from any position through the mapping of the region the position lies in. The
 * mapping of the last region of a file ends at the end of the file, unless the next file of a rolling file is mapped
 * behind it. Positions, offsets and indices relate to the region size only.
 */
public interface RegionMetrics {
    /**
     * Returns the region size, the number of bytes from one region start position to the next.
     *
     * @return the region size in bytes, a power of two
     */
    int regionSize();

    /**
     * Returns the overlap size, the number of bytes mapped beyond the end of a region: the region size if regions are
     * mapped with overlap, the next region mapped as well, and zero otherwise. The mapping of the last region of a
     * file has no overlap if it ends at the end of the file, see {@link #mappingSize(long)}.
     *
     * @return the overlap size in bytes, the {@linkplain #regionSize() region size} or zero
     */
    int overlapSize();

    /**
     * Returns the mapping size of the region at the given position, the number of bytes mapped from its start: the
     * {@linkplain #regionSize() region size} plus the {@linkplain #overlapSize() overlap size}, or the region size
     * alone for the last region of a file whose mapping ends at the end of the file.
     * <p>
     * The position is not validated.
     *
     * @param regionPosition non-negative region position, a multiple of the region size
     * @return the mapping size in bytes, the region size, or twice the region size with overlap
     */
    long mappingSize(long regionPosition);

    /**
     * Returns the max length at the specified position: the bytes from the position to the end of its region's
     * {@linkplain #mappingSize(long) mapping}, at most {@link Integer#MAX_VALUE}, the max length of a buffer.
     * <p>
     * The position is not validated, see {@link DynamicMapping#maxLengthAtPosition(long)} for a variant accepting any
     * position.
     *
     * @param position non-negative position
     * @return the max length at the specified position, at least one
     */
    int maxLengthAtPosition(long position);

    /**
     * Returns the safe length for positions that are a multiple of the given alignment: the length that fits at every
     * such position, since its offset within its region is at most region size minus alignment. This is the
     * {@linkplain #overlapSize() overlap size} plus alignment, at most {@link Integer#MAX_VALUE}, except in the last
     * region of a file whose mapping ends at the end of the file, where the length must fit before the file end.
     * <p>
     * The alignment is not validated, see {@link DynamicMapping#safeLength(int)} for a validating variant.
     *
     * @param alignment the alignment of positions, a power of two no greater than the region size
     * @return the length that fits at every position that is a multiple of alignment, but in the last region of a file
     *         whose mapping ends at the end of the file
     */
    int safeLength(int alignment);

    /**
     * Returns the region byte offset given the absolute byte position.
     *
     * @param position non-negative region position value, a zero-based memory byte addresses
     * @return the byte offset within a region given the absolute byte position
     */
    int regionOffset(long position);

    /**
     * Returns the region start position given an arbitrary position. A region start position is a multiple of the
     * {@linkplain #regionSize() region size}.
     *
     * @param position non-negative region position value, a zero-based memory byte addresses
     * @return the region start position, a multiple of the {@linkplain #regionSize() region size}
     */
    long regionPosition(long position);

    /**
     * Returns the region index given the absolute byte position. Region index is a zero based region enumerator, and
     * each region contains {@code n = regionSize()} bytes.
     *
     * @param position non-negative region position value, a zero-based memory byte addresses
     * @return the zero-based region index
     */
    long regionIndex(long position);

    /**
     * Returns the region start position given a region index.
     *
     * @param index non-negative region index
     * @return the region start position, a multiple of the {@linkplain #regionSize() region size}
     */
    long regionPositionByIndex(long index);
}
