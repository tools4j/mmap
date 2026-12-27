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

import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;
import org.tools4j.mmap.core.internal.Pages;
import org.tools4j.mmap.core.unsafe.Unsafe;

import static org.tools4j.mmap.core.internal.CacheLines.PADDING_LENGTH;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_ADDRESS;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_POSITION;

/**
 * The region a mapping is on, shared with the toucher of its run-ahead mapper: the mapping publishes the region's
 * address and its position in it, once per page, and the toucher holds the region on the mapping-ahead thread while
 * touching ahead of the position. A region the mapping leaves while held stays mapped until the toucher released it,
 * and is unmapped by the mapping at a later region change, or on close, which waits for the release. One mapping
 * per cell.
 * <p>
 * The toucher holds the region by setting {@link #HELD} in the address with an atomic or, and releases it with a CAS
 * clearing the bit, which fails if the mapping exchanged the address meanwhile; it then counts the release instead,
 * a count rather than the released address, which would be ambiguous after the mapping moved back to the region. The
 * mapping numbers the regions it leaves while held, and unmaps such a deferred region once the count reaches its
 * number. One deferred region at a time suffices: the toucher holds one region at a time, and counts the release of
 * a deferred region before it holds the next one, which the mapping sees with the {@code HELD} bit it exchanges. The
 * mapping moving back to the deferred region reuses it, so that it is never mapped twice.
 * <p>
 * Address, position and release count are on 128-byte pairs of their own: the toucher writes the address once per
 * round with something to touch, and the count rarely, the mapping writes the position once per page, and the address
 * once per region.
 */
@Unsafe
public final class TouchAheadCell {
    /** The bit of the address set while the toucher holds the region, never set in an address */
    private static final long HELD = Long.MIN_VALUE;
    private static final int PAGE_SHIFT = Integer.numberOfTrailingZeros(Pages.PAGE_SIZE);
    private static final int ADDRESS_OFFSET = PADDING_LENGTH;
    private static final int POSITION_OFFSET = 2 * PADDING_LENGTH;
    private static final int RELEASES_OFFSET = 3 * PADDING_LENGTH;
    private static final int LENGTH = 5 * PADDING_LENGTH;

    //NOTE: allocated once on creation, padded on both sides
    private final MutableMemoryBuffer cells = MemoryBuffers.allocateDirect(LENGTH, PADDING_LENGTH);
    //NOTE: mapping thread only from here
    /** The page of the position published last */
    private long publishedPage = -1;
    /** The number of regions left while held so far, the last one's the number of the deferred region */
    private long deferrals;
    /** The number of the deferred region, zero if there is none */
    private long deferral;
    private long deferredPosition;
    private long deferredAddress;
    /** Whether the deferred region is the mapping's region again, so that its release only ends the deferral */
    private boolean deferredReused;

    TouchAheadCell() {
        cells.putLong(POSITION_OFFSET, NULL_POSITION);
        cells.putLong(RELEASES_OFFSET, 0);
        cells.putLongRelease(ADDRESS_OFFSET, NULL_ADDRESS);
    }

    /**
     * Publishes the position after a move within the region, if on another page than the one published last.
     *
     * @param position the mapping's position
     */
    public void moved(final long position) {
        final long page = position >>> PAGE_SHIFT;
        if (page != publishedPage) {
            publishedPage = page;
            cells.putLongOpaque(POSITION_OFFSET, position);
        }
    }

    /**
     * Returns the address of the region if it is deferred, so that the mapping moving back to it reuses it rather than
     * mapping it again.
     *
     * @param regionPosition the position of the region
     * @return the address of the deferred region at the position, or {@code NULL_ADDRESS} if not deferred
     */
    public long deferredAddress(final long regionPosition) {
        return deferral != 0 && deferredPosition == regionPosition ? deferredAddress : NULL_ADDRESS;
    }

    /**
     * Publishes the region and position after moving to another region, and leaves the old region: unmaps it unless
     * held, deferring it then; unmaps a deferred region released meanwhile.
     *
     * @param position          the mapping's position
     * @param regionPosition    the position of the region moved to
     * @param regionAddress     the address of the region moved to, mapped or the {@linkplain #deferredAddress(long)
     *                          deferred one}
     * @param oldRegionPosition the position of the region left, or {@code NULL_POSITION} if none
     * @param oldRegionAddress  the address of the region left, or {@code NULL_ADDRESS} if none
     * @param regionMapper      the region mapper to unmap through
     */
    public void regionChanged(final long position, final long regionPosition, final long regionAddress,
                              final long oldRegionPosition, final long oldRegionAddress,
                              final RegionMapper regionMapper) {
        publishedPage = position >>> PAGE_SHIFT;
        cells.putLongOpaque(POSITION_OFFSET, position);
        //NOTE: before leaving, as a release processed by leave must not unmap the region reused
        if (deferral != 0 && deferredPosition == regionPosition) {
            assert deferredAddress == regionAddress : "deferred region must be reused";
            deferredReused = true;
        }
        leave(cells.getAndSetLong(ADDRESS_OFFSET, regionAddress), oldRegionPosition, oldRegionAddress, regionMapper);
    }

    /**
     * Leaves the region on close, waiting until the toucher released it if held, and unmaps it.
     *
     * @param regionPosition the position of the region, or {@code NULL_POSITION} if none
     * @param regionAddress  the address of the region, or {@code NULL_ADDRESS} if none
     * @param regionMapper   the region mapper to unmap through
     */
    public void close(final long regionPosition, final long regionAddress, final RegionMapper regionMapper) {
        cells.putLongOpaque(POSITION_OFFSET, NULL_POSITION);
        leave(cells.getAndSetLong(ADDRESS_OFFSET, NULL_ADDRESS), regionPosition, regionAddress, regionMapper);
        //NOTE: the toucher releases after touching at most a chunk
        while (deferral != 0) {
            Thread.onSpinWait();
            unmapIfReleased(regionMapper);
        }
    }

    /** Leaves the region whose address was exchanged, the HELD bit included */
    private void leave(final long exchanged, final long regionPosition, final long regionAddress,
                       final RegionMapper regionMapper) {
        unmapIfReleased(regionMapper);
        if (deferral != 0 && deferredReused && deferredPosition == regionPosition) {
            //NOTE: still held from before it was deferred, unmapped once released
            assert (exchanged & HELD) == 0 : "deferred region held again before released";
            deferredReused = false;
        } else if ((exchanged & HELD) != 0) {
            assert deferral == 0 : "deferred region not released before holding the next one";
            deferral = ++deferrals;
            deferredPosition = regionPosition;
            deferredAddress = regionAddress;
            deferredReused = false;
        } else if (regionPosition != NULL_POSITION) {
            regionMapper.unmap(regionPosition, regionAddress);
        }
    }

    /** Ends the deferral if the deferred region was released, unmapping it unless reused */
    private void unmapIfReleased(final RegionMapper regionMapper) {
        if (deferral == 0 || cells.getLongAcquire(RELEASES_OFFSET) < deferral) {
            return;
        }
        deferral = 0;
        if (!deferredReused && deferredPosition != NULL_POSITION) {
            regionMapper.unmap(deferredPosition, deferredAddress);
        }
    }

    //NOTE: toucher thread only from here

    /** The region address, read before {@link #position()}, {@code NULL_ADDRESS} if the mapping has no region */
    long regionAddress() {
        return cells.getLongAcquire(ADDRESS_OFFSET);
    }

    /** The position, in the region of {@link #regionAddress()} or a later one */
    long position() {
        return cells.getLongOpaque(POSITION_OFFSET);
    }

    /**
     * Holds the region, returning true if it is the mapping's region still, false after releasing the region found
     * otherwise.
     *
     * @param regionAddress the region address read before
     * @return true if held, to be {@linkplain #release(long) released}
     */
    boolean hold(final long regionAddress) {
        final long held = cells.getAndBitwiseOrLong(ADDRESS_OFFSET, HELD);
        if (held == regionAddress) {
            return true;
        }
        release(held);
        return false;
    }

    /** Releases the held region, counting the release if the mapping left it meanwhile */
    void release(final long regionAddress) {
        if (!cells.compareAndSetLong(ADDRESS_OFFSET, regionAddress | HELD, regionAddress)) {
            cells.putLongRelease(RELEASES_OFFSET, cells.getLong(RELEASES_OFFSET) + 1);
        }
    }
}
