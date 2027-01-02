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

import java.util.function.LongToIntFunction;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.core.unsafe.Pages.PAGE_SIZE;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_ADDRESS;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_POSITION;

/**
 * Touches the pages of the requester's own mapping of its current region through a {@link PageToucher}, ahead of its
 * position in the direction it moves, up to a distance, forward at most an overlap past the region end, where entries
 * crossing it are accessed, and never beyond the mapping, at most a chunk per round if limited, so that no single call
 * keeps the requester's pages busy for long. The region is
 * {@linkplain TouchAheadState#hold(long) held} while touched, so that the requester leaving it meanwhile unmaps it
 * only once released. Plain state, runtime thread only.
 */
final class WindowToucher implements Describable {
    private final TouchAheadState state = new TouchAheadState();
    private final LongToIntFunction distanceAt;
    private final TouchWindow window;
    private final int regionMask;
    private final PageToucher pageToucher;

    /**
     * Constructor.
     *
     * @param distanceAt    the distance in bytes for a position of the requester, whole pages
     * @param touchedWhole  whether regions were touched whole as they were mapped ahead, so that only a sync of the
     *                      file, which write-protects pages, leaves pages to touch again
     * @param chunk         the most bytes touched per round, 0 for no limit
     * @param overlap       the bytes touched past the region end, 0 for none
     * @param regionMetrics the region metrics of the mapping
     * @param pageToucher   touches the pages
     */
    WindowToucher(final LongToIntFunction distanceAt, final boolean touchedWhole, final int chunk, final int overlap,
                  final RegionMetrics regionMetrics, final PageToucher pageToucher) {
        this.distanceAt = requireNonNull(distanceAt);
        this.window = new TouchWindow(touchedWhole, chunk, overlap, regionMetrics.regionSize());
        this.regionMask = regionMetrics.regionSize() - 1;
        this.pageToucher = requireNonNull(pageToucher);
    }

    /** The distance rounded up to whole pages, at most the region size */
    static int pages(final long distance, final int regionSize) {
        return (int) Math.min((distance + PAGE_SIZE - 1) & -PAGE_SIZE, regionSize);
    }

    /** The requester's region and position, published by its mapping */
    TouchAheadState state() {
        return state;
    }

    /**
     * Touches the next pages ahead of the requester's position, again after a sync of the file counted by the file
     * mapper.
     *
     * @return 1 if pages were touched, else 0
     */
    int touch(final FileMapper fileMapper) {
        final long address = state.regionAddress();
        if (address == NULL_ADDRESS) {
            return 0;
        }
        final long position = state.position();
        if (position < 0) {
            return 0;
        }
        final int distance = distanceAt.applyAsInt(position);
        //NOTE: the position of a region moved to since (racing) still gives a window within this region's mapping
        final long page = (position & regionMask) & -PAGE_SIZE;
        if (!window.next(address, position, page, fileMapper.syncCount(), distance) || !state.hold(address)) {
            return 0;
        }
        //NOTE: the last region of a file not continued is mapped alone
        if (!state.heldOverlap() && !window.clamp(address + regionMask + 1)) {
            state.release();
            return 0;
        }
        try {
            pageToucher.touch(window.start(), window.end() - window.start());
        } finally {
            state.release();
        }
        window.touched();
        return 1;
    }

    @Override
    public StringBuilder describeTo(final StringBuilder sb) {
        return window.describeTo(sb);
    }

    @Override
    public String toString() {
        return Describable.describe(this);
    }

    /**
     * The pages to touch next in a region's mapping, in the direction the position moves: forward from the page after
     * the position's up to the distance beyond it, at most to the limit past the region start, backward the distance
     * before the position's page, both including the position's page after a sync, without those touched already, at
     * most a chunk. A new region, a change of direction or a sync starts touching anew. Plain state, one thread only.
     */
    static final class TouchWindow implements Describable {
        private final boolean touchedWhole;
        /** The most bytes touched per round, 0 for no limit */
        private final int chunk;
        /**
         * The end of the window past the region start: the region end plus the overlap touched, as pages further are
         * touched through the next region's mapping
         */
        private final long limit;
        private long regionAddress = NULL_ADDRESS;
        private long syncCount;
        private long previousPosition = NULL_POSITION;
        private boolean backward;
        /** The edge of the pages touched in the direction of the position: forward their end, backward their start */
        private long touched;
        private long start;
        private long end;

        TouchWindow(final boolean touchedWhole, final int chunk, final int overlap, final int regionSize) {
            this.touchedWhole = touchedWhole;
            this.chunk = chunk == 0 ? 0 : pages(chunk, regionSize);
            this.limit = (long) regionSize + pages(overlap, regionSize);
        }

        /**
         * Moves the window to the position's page in the region's mapping, returning whether there are pages to touch,
         * from {@link #start()} to {@link #end()}.
         *
         * @param address  the address of the region's mapping
         * @param position the position, telling the direction
         * @param page     the offset of the position's page in the region
         * @param sync     the file's sync count
         * @param distance the distance to touch ahead of the position's page in bytes
         */
        boolean next(final long address, final long position, final long page, final long sync, final int distance) {
            final boolean synced = sync != syncCount;
            final boolean back = position == previousPosition ? backward : position < previousPosition;
            previousPosition = position;
            //NOTE: the requester faulted its own page in already, unless a sync write-protected it since
            final long own = synced ? 0 : PAGE_SIZE;
            final long from = address + (back ? Math.max(page - distance, 0) : page + own);
            final long to = address + (back ? page + PAGE_SIZE - own : Math.min(page + PAGE_SIZE + distance, limit));
            if (address != regionAddress || back != backward || synced) {
                regionAddress = address;
                syncCount = sync;
                backward = back;
                //NOTE: whole regions were touched as they were mapped ahead
                final boolean whole = touchedWhole && !synced;
                touched = back ? (whole ? from : to) : (whole ? to : from);
            }
            if (back) {
                end = Math.min(to, touched);
                if (from >= end) {
                    return false;
                }
                start = chunk == 0 ? from : Math.max(from, end - chunk);
            } else {
                start = Math.max(from, touched);
                if (start >= to) {
                    return false;
                }
                end = chunk == 0 ? to : Math.min(to, start + chunk);
            }
            return true;
        }

        /**
         * Ends the window at the end of a region mapped alone, which only forward windows reach; if nothing is left to
         * touch, the window counts as touched, so that it isn't tried again for the region.
         *
         * @param mappingEnd the address after the region's mapping
         * @return true if there are pages to touch
         */
        boolean clamp(final long mappingEnd) {
            if (end <= mappingEnd) {
                return true;
            }
            end = mappingEnd;
            if (start < end) {
                return true;
            }
            touched = regionAddress + limit;
            return false;
        }

        /** The address of the first page to touch */
        long start() {
            return start;
        }

        /** The address after the last page to touch */
        long end() {
            return end;
        }

        /** Marks the pages from {@link #start()} to {@link #end()} touched */
        void touched() {
            touched = backward ? start : end;
        }

        @Override
        public StringBuilder describeTo(final StringBuilder sb) {
            return sb.append("chunk=").append(chunk);
        }

        @Override
        public String toString() {
            return Describable.describe(this);
        }
    }
}
