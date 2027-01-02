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

import org.tools4j.mmap.core.base.Describable;
import org.tools4j.mmap.mapping.api.RegionMetrics;

import static java.util.Objects.requireNonNull;

/**
 * Touches each region mapped ahead whole, and an overlap past its end where mapped with the next region, before the
 * requester uses it, in either direction; a region mapped again is a new mapping and touched again. After a sync of a writable file on disk, which write-protects pages, it touches
 * the requester's region again through a {@link WindowToucher}, from the position's page to the end of the mapping in
 * the direction the requester moves. Plain state, runtime thread only.
 */
final class RegionAheadToucher implements AheadToucher {
    private final RegionMetrics regionMetrics;
    /** The bytes touched from the region start where mapped with the next region: the region and the overlap */
    private final long touchLength;
    private final PageToucher pageToucher;
    /** Touches the requester's region again after a sync, null if not retouched */
    private final WindowToucher retoucher;
    private final AheadMapper.MappedCallback mappedCallback = this::onMapped;

    /**
     * Constructor.
     *
     * @param retouchesAfterSync whether the requester's region is touched again after a sync of the file, as for
     *                           writable files on disk
     * @param chunk              the most bytes touched per round after a sync, 0 for no limit
     * @param overlap            the bytes touched past the region end, 0 for none
     * @param regionMetrics      the region metrics of the mapping
     * @param pageToucher        touches the pages
     */
    RegionAheadToucher(final boolean retouchesAfterSync, final int chunk, final int overlap,
                       final RegionMetrics regionMetrics, final PageToucher pageToucher) {
        this.regionMetrics = regionMetrics;
        this.touchLength = (long) regionMetrics.regionSize() + WindowToucher.pages(overlap, regionMetrics.regionSize());
        this.pageToucher = requireNonNull(pageToucher);
        //NOTE: the distance function captures the region size, allocated once on creation
        final int distance = regionMetrics.regionSize();
        this.retoucher = retouchesAfterSync ?
                new WindowToucher(position -> distance, true, chunk, overlap, regionMetrics, pageToucher) : null;
    }

    @Override
    public TouchAheadState state() {
        return retoucher == null ? null : retoucher.state();
    }

    @Override
    public AheadMapper.MappedCallback mappedCallback() {
        return mappedCallback;
    }

    private void onMapped(final long position, final long address) {
        pageToucher.touch(address, Math.min(touchLength, regionMetrics.mappingSize(position)));
    }

    @Override
    public int touch(final FileMapper fileMapper) {
        return retoucher == null ? 0 : retoucher.touch(fileMapper);
    }

    @Override
    public StringBuilder describeTo(final StringBuilder sb) {
        sb.append("(whole");
        return (retoucher == null ? sb : retoucher.describeTo(sb.append("|retouchAfterSync|"))).append(')');
    }

    @Override
    public String toString() {
        return Describable.describe(this);
    }
}
