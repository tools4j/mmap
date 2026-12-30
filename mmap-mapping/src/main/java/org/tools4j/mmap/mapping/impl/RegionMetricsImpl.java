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
package org.tools4j.mmap.mapping.impl;

import org.tools4j.mmap.mapping.api.RegionMetrics;

import static org.tools4j.mmap.core.internal.PowersOfTwo.isPowerOfTwo;

public final class RegionMetricsImpl implements RegionMetrics {
    /** Position in a file of no region, so that no region is the last one of its file */
    private static final long NO_LAST_REGION = -1;

    private final int regionSize;
    private final int overlapSize;
    private final long fileSize;
    private final boolean continuousAcrossFiles;
    private final int offsetMask;
    private final long regionMask;
    private final int regionShift;
    private final long fileMask;
    /** Position in its file of the last region of a file if its mapping ends at the file end, else NO_LAST_REGION */
    private final long lastRegionInFile;

    /**
     * Constructor for region metrics.
     *
     * @param regionSize            the region size, a power of two
     * @param overlap               true if regions are mapped with overlap, the next region mapped as well
     * @param fileSize              the size of a file, a power of two and a multiple of the region size; the mapping of
     *                              the last region of a file ends at its end, unless continuous across files
     * @param continuousAcrossFiles true if the mapping of the last region of a file continues with the next file
     * @throws IllegalArgumentException if region size or file size is invalid
     */
    public RegionMetricsImpl(final int regionSize,
                             final boolean overlap,
                             final long fileSize,
                             final boolean continuousAcrossFiles) {
        if (!isPowerOfTwo(regionSize)) {
            throw new IllegalArgumentException("Region size must be a positive power of 2: " + regionSize);
        }
        if (!isPowerOfTwo(fileSize) || fileSize < regionSize) {
            throw new IllegalArgumentException("File size must be a power of 2 and at least region size " +
                    regionSize + ": " + fileSize);
        }
        this.regionSize = regionSize;
        this.overlapSize = overlap ? regionSize : 0;
        this.fileSize = fileSize;
        this.continuousAcrossFiles = continuousAcrossFiles;
        this.offsetMask = regionSize - 1;
        this.regionMask = -regionSize;
        this.regionShift = Integer.SIZE - Integer.numberOfLeadingZeros(regionSize - 1);
        this.fileMask = fileSize - 1;
        this.lastRegionInFile = overlap && !continuousAcrossFiles ? fileSize - regionSize : NO_LAST_REGION;
    }

    @Override
    public int regionSize() {
        return regionSize;
    }

    @Override
    public int overlapSize() {
        return overlapSize;
    }

    @Override
    public long mappingSize(final long regionPosition) {
        return (regionPosition & fileMask) == lastRegionInFile ? regionSize : (long) regionSize + overlapSize;
    }

    @Override
    public int maxLengthAtPosition(final long position) {
        return (int) Math.min(mappingSize(regionPosition(position)) - regionOffset(position), Integer.MAX_VALUE);
    }

    @Override
    public int safeLength(final int alignment) {
        return (int) Math.min((long) overlapSize + alignment, Integer.MAX_VALUE);
    }

    @Override
    public int regionOffset(final long position) {
        return (int)(position & offsetMask);
    }

    @Override
    public long regionPosition(final long position) {
        return position & regionMask;
    }

    @Override
    public long regionIndex(final long position) {
        return position >>> regionShift;
    }

    @Override
    public long regionPositionByIndex(final long index) {
        return index << regionShift;
    }

    @Override
    public String toString() {
        return "RegionMetricsImpl:regionSize=" + regionSize + "|overlapSize=" + overlapSize + "|fileSize=" + fileSize +
                "|continuousAcrossFiles=" + continuousAcrossFiles;
    }
}
