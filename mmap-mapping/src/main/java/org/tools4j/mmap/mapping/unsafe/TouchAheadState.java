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

import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;
import org.tools4j.mmap.core.unsafe.Pages;
import org.tools4j.mmap.core.unsafe.Unsafe;

import static org.tools4j.mmap.core.platform.CacheLines.PADDING_LENGTH;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_ADDRESS;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_POSITION;

/**
 * The region a mapping is on, shared with the toucher of its async region mapper: the mapping publishes the region's
 * address and its position in it, once per page, and the toucher holds the region on the mapping-ahead thread while
 * touching ahead of the position. A region the mapping leaves while held stays mapped until the toucher released it,
 * and is unmapped by the mapping at a later region change, or on close, which waits for the release. One mapping
 * per instance.
 * <p>
 * Two words hold a region address each, with flag bits in its page offset: {@link #OVERLAP}, set by the mapping with
 * the address for a region mapped with the next one, {@link #LEFT}, set and cleared by the mapping, for a region it
 * left that is still mapped, and {@link #HELD}, set and cleared by the toucher. A word
 * without flags is live, the mapping's region; at most one word is live, except while the mapping moves back to the
 * region it left, and at most one is held, as the toucher holds one region at a time. So a word is always free for
 * the next region once left regions not held are unmapped. The toucher holds only a live word, by a CAS from the
 * value it read, and the mapping leaves a region by a CAS to zero, or marks it left if held.
 * <p>
 * The words share a 128-byte pair, written by both threads once per region or touching round, the position is on a
 * pair of its own, written by the mapping once per page.
 */
@Unsafe
public final class TouchAheadState {
    /** The bit of a word set while the mapping left the region, never set in an address */
    private static final long LEFT = 1;
    /** The bit of a word set while the toucher holds the region, never set in an address */
    private static final long HELD = 2;
    /** The bit of a word set if the region is mapped with the next one, never set in an address */
    private static final long OVERLAP = 4;
    private static final long FLAGS = LEFT | HELD | OVERLAP;
    private static final int PAGE_SHIFT = Integer.numberOfTrailingZeros(Pages.PAGE_SIZE);
    private static final int WORDS = 2;
    private static final int WORD_OFFSET = PADDING_LENGTH;
    private static final int POSITION_OFFSET = 2 * PADDING_LENGTH;
    private static final int LENGTH = 4 * PADDING_LENGTH;

    //NOTE: allocated once on creation, padded on both sides
    private final MutableMemoryBuffer buffer = MemoryBuffers.allocateDirect(LENGTH, PADDING_LENGTH);
    //NOTE: mapping thread only from here
    /** The region positions of the words, for unmapping left regions; allocated once on creation */
    private final long[] regionPositions = new long[WORDS];
    /** The page of the position published last */
    private long publishedPage = -1;
    /** The live word of the mapping's region, -1 if none */
    private int live = -1;
    //NOTE: toucher thread only
    /** The offset of the word held */
    private int heldOffset;
    /** Whether the region held is mapped with the next one */
    private boolean heldOverlap;

    TouchAheadState() {
        buffer.putLong(POSITION_OFFSET, NULL_POSITION);
        buffer.putLong(wordOffset(0), NULL_ADDRESS);
        buffer.putLongRelease(wordOffset(1), NULL_ADDRESS);
    }

    private static int wordOffset(final int word) {
        return WORD_OFFSET + word * Long.BYTES;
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
            buffer.putLongOpaque(POSITION_OFFSET, position);
        }
    }

    /**
     * Reuses the region the mapping left if it is still mapped, so that the mapping moving back to it doesn't map it
     * again; the mapping then moves to it with {@link #regionChanged(long, long, long, boolean, long, long, RegionMapper)
     * regionChanged(..)}.
     *
     * @param regionPosition the position of the region
     * @return the address of the region left at the position, or {@code NULL_ADDRESS} if none
     */
    public long reuse(final long regionPosition) {
        for (int word = 0; word < WORDS; word++) {
            final int offset = wordOffset(word);
            //NOTE: LEFT and the address are the mapping's own writes, HELD is masked
            final long value = buffer.getLongOpaque(offset);
            if ((value & LEFT) != 0 && regionPositions[word] == regionPosition) {
                return buffer.getAndBitwiseAndLong(offset, ~LEFT) & ~FLAGS;
            }
        }
        return NULL_ADDRESS;
    }

    /**
     * Publishes the region and position after moving to another region, mapped or {@linkplain #reuse(long) reused},
     * and leaves the old region: unmaps it unless held, marking it left then; unmaps left regions released meanwhile.
     *
     * @param position          the mapping's position
     * @param regionPosition    the position of the region moved to
     * @param regionAddress     the address of the region moved to
     * @param overlap           whether the region moved to is mapped with the next one
     * @param oldRegionPosition the position of the region left, or {@code NULL_POSITION} if none
     * @param oldRegionAddress  the address of the region left, or {@code NULL_ADDRESS} if none
     * @param regionMapper      the region mapper to unmap through
     */
    public void regionChanged(final long position, final long regionPosition, final long regionAddress,
                              final boolean overlap, final long oldRegionPosition, final long oldRegionAddress,
                              final RegionMapper regionMapper) {
        assert (regionAddress & FLAGS) == 0 : "region address must be page aligned";
        publishedPage = position >>> PAGE_SHIFT;
        buffer.putLongOpaque(POSITION_OFFSET, position);
        leave(oldRegionPosition, oldRegionAddress, regionMapper);
        unmapReleased(regionMapper);
        live = reusedOrFreeWord(regionAddress);
        if (buffer.getLongOpaque(wordOffset(live)) == NULL_ADDRESS) {
            regionPositions[live] = regionPosition;
            buffer.putLongRelease(wordOffset(live), overlap ? regionAddress | OVERLAP : regionAddress);
        }
    }

    /**
     * Leaves the region on close, waiting until the toucher released it if held, and unmaps it.
     *
     * @param regionPosition the position of the region, or {@code NULL_POSITION} if none
     * @param regionAddress  the address of the region, or {@code NULL_ADDRESS} if none
     * @param regionMapper   the region mapper to unmap through
     */
    public void close(final long regionPosition, final long regionAddress, final RegionMapper regionMapper) {
        buffer.putLongOpaque(POSITION_OFFSET, NULL_POSITION);
        leave(regionPosition, regionAddress, regionMapper);
        //NOTE: the toucher releases after touching at most a chunk
        while (unmapReleased(regionMapper)) {
            Thread.onSpinWait();
        }
    }

    /** Leaves the live region: unmaps it unless held, marking it left then */
    private void leave(final long regionPosition, final long regionAddress, final RegionMapper regionMapper) {
        if (live < 0) {
            return;
        }
        final int offset = wordOffset(live);
        live = -1;
        //NOTE: OVERLAP and the address are the mapping's own writes, HELD makes the CAS fail
        final long value = regionAddress | (buffer.getLongOpaque(offset) & OVERLAP);
        if (buffer.compareAndSetLong(offset, value, NULL_ADDRESS)) {
            regionMapper.unmap(regionPosition, regionAddress);
        } else {
            final long left = buffer.getAndBitwiseOrLong(offset, LEFT);
            assert (left & ~FLAGS) == regionAddress : "live word must hold the region left";
        }
    }

    /** Unmaps the left regions released, returning true if one is still held */
    private boolean unmapReleased(final RegionMapper regionMapper) {
        boolean held = false;
        for (int word = 0; word < WORDS; word++) {
            final int offset = wordOffset(word);
            final long value = buffer.getLongAcquire(offset);
            if ((value & (LEFT | HELD)) == LEFT) {
                //NOTE: the toucher never changes a left word it doesn't hold
                buffer.putLongRelease(offset, NULL_ADDRESS);
                regionMapper.unmap(regionPositions[word], value & ~FLAGS);
            } else if ((value & HELD) != 0) {
                held = true;
            }
        }
        return held;
    }

    /** The live word of the region reused, else a free one */
    private int reusedOrFreeWord(final long regionAddress) {
        int free = -1;
        for (int word = 0; word < WORDS; word++) {
            //NOTE: the flags but HELD and the address are the mapping's own writes
            final long value = buffer.getLongOpaque(wordOffset(word));
            if ((value & ~(HELD | OVERLAP)) == regionAddress) {
                return word;
            }
            if (value == NULL_ADDRESS && free < 0) {
                free = word;
            }
        }
        assert free >= 0 : "a word must be free, as the toucher holds one region at a time";
        return free;
    }

    //NOTE: toucher thread only from here

    /** The live region's address, read before {@link #position()}, {@code NULL_ADDRESS} if there is none */
    long regionAddress() {
        for (int word = 0; word < WORDS; word++) {
            final long value = buffer.getLongAcquire(wordOffset(word));
            if ((value & (LEFT | HELD)) == 0 && value != NULL_ADDRESS) {
                return value & ~OVERLAP;
            }
        }
        return NULL_ADDRESS;
    }

    /** The position, in the region of {@link #regionAddress()} or of one moved to since */
    long position() {
        return buffer.getLongOpaque(POSITION_OFFSET);
    }

    /**
     * Holds the region if it is still live.
     *
     * @param regionAddress the region address read before
     * @return true if held, to be {@linkplain #release() released}
     */
    boolean hold(final long regionAddress) {
        for (int word = 0; word < WORDS; word++) {
            final int offset = wordOffset(word);
            final long value = buffer.getLongOpaque(offset);
            if ((value & ~OVERLAP) == regionAddress && buffer.compareAndSetLong(offset, value, value | HELD)) {
                heldOffset = offset;
                heldOverlap = (value & OVERLAP) != 0;
                return true;
            }
        }
        return false;
    }

    /** Whether the region {@linkplain #hold(long) held} is mapped with the next one */
    boolean heldOverlap() {
        return heldOverlap;
    }

    /** Releases the region held */
    void release() {
        buffer.getAndBitwiseAndLong(heldOffset, ~HELD);
    }
}
