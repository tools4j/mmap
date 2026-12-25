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
import org.tools4j.mmap.core.unsafe.Unsafe;
import org.tools4j.mmap.core.unsafe.UnsafeAccess;

import static org.tools4j.mmap.core.internal.CacheLines.PADDING_LENGTH;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_ADDRESS;

/**
 * The address of the region a mapping is on and its position in it, published by the mapping for touching ahead of
 * the position on the mapping-ahead thread. The position is published once per page.
 * <p>
 * Prototype: the address is touched through {@code madvise} only, which fails rather than crashes on an address no
 * longer mapped; the region is not held while touched.
 */
@Unsafe
public final class TouchAheadCursor {
    private static final int PAGE_SHIFT = Integer.numberOfTrailingZeros(UnsafeAccess.pageSize());
    private static final int ADDRESS_OFFSET = PADDING_LENGTH;
    private static final int POSITION_OFFSET = ADDRESS_OFFSET + Long.BYTES;
    private static final int LENGTH = 3 * PADDING_LENGTH;

    //NOTE: allocated once on creation, address and position written by the mapping thread only, padded on both sides
    private final MutableMemoryBuffer cells = MemoryBuffers.allocateDirect(LENGTH, PADDING_LENGTH);
    /** The page of the position published last, mapping thread only */
    private long publishedPage = -1;

    TouchAheadCursor() {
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
     * Publishes the region address and position after moving to another region, or {@code NULL_ADDRESS} if the
     * mapping has no region any more.
     *
     * @param position      the mapping's position
     * @param regionAddress the address of the region mapped, or {@code NULL_ADDRESS}
     */
    public void regionChanged(final long position, final long regionAddress) {
        publishedPage = position >>> PAGE_SHIFT;
        cells.putLongOpaque(POSITION_OFFSET, position);
        cells.putLongRelease(ADDRESS_OFFSET, regionAddress);
    }

    /** The region address, read before {@link #position()} */
    long regionAddress() {
        return cells.getLongAcquire(ADDRESS_OFFSET);
    }

    /** The position, in the region of {@link #regionAddress()} or a later one */
    long position() {
        return cells.getLongOpaque(POSITION_OFFSET);
    }
}
