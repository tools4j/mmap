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
package org.tools4j.mmap.queue.impl;

import org.tools4j.mmap.queue.api.Index;
import org.tools4j.mmap.mapping.api.DynamicMapping;
import org.tools4j.mmap.mapping.api.DynamicMutableMapping;

/**
 * Methods to encode and decode header values, and related methods.
 */
enum Headers {
    ;
    public static final int HEADER_LENGTH = Long.BYTES;
    private static final int HEADER_SHIFT = 3;

    /**
     * This is the logarithm base 2 of {@link #PAYLOAD_GRANULARITY} used to shift the payload position to erase the
     * unused zero bits.
     */
    public static final int PAYLOAD_GRANULARITY_BITS = 3;

    /**
     * Payload granularity is 8 bytes, which gives good word alignment and very little wasted storage.
     * Every entry starts with an 8-byte {@linkplain org.tools4j.mmap.queue.api.EntryHeader entry header}, so the entry
     * data is 8-byte aligned, and at most 7 bytes are wasted to padding after the data.
     */
    public static final long PAYLOAD_GRANULARITY = 1L << PAYLOAD_GRANULARITY_BITS;


    /**
     * One byte for appender ID
     */
    public static final int APPENDER_ID_BITS = Byte.SIZE;
    /**
     * At most 256 appenders, whose IDs are kept in the {@linkplain QueueMetaFile queue meta file}
     */
    public static final int MAX_APPENDERS = 1 << APPENDER_ID_BITS;
    /**
     * Maximum allowed appender ID is 255.
     */
    public static final int MAX_APPENDER_ID = MAX_APPENDERS - 1;
    /**
     * Minimum allowed appender ID is 0.
     */
    public static final int MIN_APPENDER_ID = 0;

    private static final long APPENDER_ID_MASK = (MAX_APPENDERS - 1);
    private static final long APPENDER_ID_HEADER_MASK = APPENDER_ID_MASK;
    private static final int ADJUSTED_POSITION_SHIFT = APPENDER_ID_BITS - PAYLOAD_GRANULARITY_BITS;
    private static final long ADJUSTED_POSITION_HEADER_MASK = ~APPENDER_ID_HEADER_MASK;
    private static final long ADJUSTED_POSITION_MASK = ADJUSTED_POSITION_HEADER_MASK >>> ADJUSTED_POSITION_SHIFT;
    private static final long ADJUSTED_POSITION_MASK16 = ADJUSTED_POSITION_HEADER_MASK >>> (8+ADJUSTED_POSITION_SHIFT);

    private static final long PAYLOAD_POSITION_ADJUSTMENT = PAYLOAD_GRANULARITY;
    /**
     * Max payload position is 576,460,752,303,423,472, which is > 500,000 terabytes.
     */
    public static final long MAX_PAYLOAD_POSITION = ADJUSTED_POSITION_MASK - PAYLOAD_POSITION_ADJUSTMENT;

    /**
     * Header position cannot be negative and must be a multiple of {@link #HEADER_LENGTH}
     */
    private static final long HEADER_POSITION_MASK = Long.MAX_VALUE & -HEADER_LENGTH;

    /**
     * Mapping of entry index to position to minimize updating of the same cache line when writing sequential entries.
     * <p>
     * NOTES: <pre>
     *    - the StepBijection algorithm is used, inlined here to allow for compiler optimizations (the reference
     *      implementation is in the tests, which check the inlined constants against it)
     *    - block size is 4096 bytes which is typically the size of a memory page (64*64 bytes for a cache line
     *      length of 64)
     *    - all constants are part of the queue format (see QueueMetaFile) and must not depend on the platform
     *    - step size is 31 because
     *        (i) the compiler can multiply efficiently
     *        (ii) 31*HEADER_LENGTH is large enough to be false-sharing safe (i.e. at least 3*CACHE_LINE_LENGTH)
     * </pre>
     */
    static final int BIJECTION_STEP_FW = 31;
    static final int BIJECTION_STEP_BW = 479;
    static final int BIJECTION_BLOCK_SIZE = 4096/HEADER_LENGTH;
    private static final long BIJECTION_BLOCK_MASK_LO = BIJECTION_BLOCK_SIZE - 1;
    private static final long BIJECTION_BLOCK_MASK_HI = ~BIJECTION_BLOCK_MASK_LO;
    public static final long NULL_HEADER = 0;


    public static int appenderId(final long header) {
        return (int) (header & APPENDER_ID_HEADER_MASK);
    }

    public static long payloadPosition(final long header) {
        return ((header & ADJUSTED_POSITION_HEADER_MASK) >>> ADJUSTED_POSITION_SHIFT) - PAYLOAD_POSITION_ADJUSTMENT;
    }

    private static long payloadBytesWithPadding(final int payloadBytes) {
        return ((payloadBytes + PAYLOAD_GRANULARITY - 1) >>> PAYLOAD_GRANULARITY_BITS) << PAYLOAD_GRANULARITY_BITS;
    }

    public static long nextPayloadPosition(final long currentPayloadPosition, final int currentPayloadBytes) {
        assert validPayloadPosition(currentPayloadPosition) : "currentPayloadPosition must be valid";
        assert currentPayloadBytes >= 0 : "currentPayloadBytes must not be negative";
        return currentPayloadPosition + payloadBytesWithPadding(currentPayloadBytes);
    }

    public static boolean validAppenderId(final int appenderId) {
        return appenderId == (appenderId & APPENDER_ID_MASK);
    }

    public static boolean validPayloadPosition(final long payloadPosition) {
        final long adjustedPosition = payloadPosition + PAYLOAD_POSITION_ADJUSTMENT;
        return payloadPosition >= 0 && adjustedPosition == (adjustedPosition & ADJUSTED_POSITION_MASK);
    }

    public static boolean validHeaderPosition(final long headerPosition) {
        return headerPosition == (headerPosition & HEADER_POSITION_MASK);
    }

    public static boolean validIndex(final long index) {
        return index >= Index.FIRST && index <= Index.MAX;
    }

    public static int validateAppenderId(final int appenderId) {
        if (validAppenderId(appenderId)) {
            return appenderId;
        }
        if (appenderId > MAX_APPENDER_ID) {
            throw new IllegalArgumentException("Appender ID " + appenderId + " exceeds max allowed value "
                    + MAX_APPENDER_ID);
        }
        //should never happen: negative value
        throw new IllegalArgumentException("Invalid appender ID " + appenderId);
    }

    public static long validatePayloadPosition(final long payloadPosition) {
        if (validPayloadPosition(payloadPosition)) {
            return payloadPosition;
        }
        if (payloadPosition > MAX_PAYLOAD_POSITION) {
            throw new IllegalArgumentException("Payload position " + payloadPosition + " exceeds max allowed value "
                    + MAX_PAYLOAD_POSITION);
        }
        //should never happen: negative or not multiple of PAYLOAD_GRANULARITY
        throw new IllegalArgumentException("Invalid payload position " + payloadPosition);
    }

    public static long header(final int appenderId, final long payloadPosition) {
        assert validAppenderId(appenderId) : "appenderId is invalid";
        assert validPayloadPosition(payloadPosition) : "payloadPosition is invalid";
        final long adjustedPosition = payloadPosition + PAYLOAD_POSITION_ADJUSTMENT;
        return (appenderId & APPENDER_ID_HEADER_MASK) | ((adjustedPosition << ADJUSTED_POSITION_SHIFT) & ADJUSTED_POSITION_HEADER_MASK);
    }

    public static long moveAndGetHeader(final DynamicMapping header, final long index) {
        return moveToHeaderIndex(header, index) ? header.buffer().getLongAcquire(0) : NULL_HEADER;
    }

    public static boolean moveToHeaderIndex(final DynamicMapping header, final long index) {
        final long position = headerPositionForIndex(index);
        return header.moveTo(position, HEADER_LENGTH);
    }

    /**
     * Returns the header at the given index like {@link #moveAndGetHeader(DynamicMapping, long)}, but reads
     * {@link #NULL_HEADER} for a header region that does not exist yet instead of creating or extending a header file.
     */
    public static long probeHeader(final DynamicMapping header, final long index) {
        final long position = headerPositionForIndex(index);
        return header.moveToExisting(position, HEADER_LENGTH) ? header.buffer().getLongAcquire(0) : NULL_HEADER;
    }

    public static long headerPositionForIndex(final long index) {
        assert validIndex(index) : "index is invalid";
        return bijectionStep(index, BIJECTION_STEP_FW) << HEADER_SHIFT;
    }

    public static long indexForHeaderPosition(final long position) {
        assert validHeaderPosition(position) : "header position is invalid";
        return bijectionStep(position >>> HEADER_SHIFT, BIJECTION_STEP_BW);
    }

    private static long bijectionStep(final long index, final int increment) {
        final long product = index * increment;
        return (index & BIJECTION_BLOCK_MASK_HI) | (product & BIJECTION_BLOCK_MASK_LO);
    }

    /**
     * Clears the headers of the entries from the last index down to the first index, syncing each block of headers,
     * which lies within one page, before clearing those of lower indices, so that the headers stay dense if this is
     * interrupted, also on disk.
     *
     * @param header     the header mapping for writing
     * @param firstIndex the index of the first entry to remove
     * @param lastIndex  the index of the last entry to remove, from which clearing starts
     * @param queueName  the name of the queue, for exceptions
     * @throws IllegalStateException if moving to a header fails
     */
    static void clearHeaders(final DynamicMutableMapping header,
                             final long firstIndex,
                             final long lastIndex,
                             final String queueName) {
        for (long index = lastIndex; index >= firstIndex; index--) {
            if (!moveToHeaderIndex(header, index)) {
                throw new IllegalStateException("Moving to header of entry " + index + " failed for queue '" +
                        queueName + "'");
            }
            header.buffer().putLongRelease(0, NULL_HEADER);
            if (index == firstIndex || (index & (BIJECTION_BLOCK_SIZE - 1)) == 0) {
                header.sync();
            }
        }
    }

    public static boolean hasNonEmptyHeaderAt(final DynamicMapping header, final long index) {
        return index >= Index.FIRST && index <= Index.MAX && moveAndGetHeader(header, index) != NULL_HEADER;
    }

    private static long mid(final long a, final long b) {
        return (a >>> 1) + (b >>> 1) + (a & b & 0x1L);
    }

    public static long binarySearchAndGetLastHeader(final DynamicMapping header, final long startIndex) {
        final long lastIndex = binarySearchLastIndex(header, startIndex);
        return lastIndex != Index.NULL ? moveAndGetHeader(header, lastIndex) : NULL_HEADER;
    }

    /**
     * Returns the last index with a non-empty header, searching from the start index, or {@link Index#NULL} if the
     * header at the start index is empty. Headers are dense, so the search gallops forward from the start index and
     * then bisects, probing only header regions that exist; the header mapping is left at the last probed index.
     */
    public static long binarySearchLastIndex(final DynamicMapping header, final long startIndex) {
        if (startIndex < Index.FIRST || startIndex > Index.MAX) {
            throw new IllegalArgumentException("Invalid start index: " + startIndex);
        }
        if (NULL_HEADER == probeHeader(header, startIndex)) {
            return Index.NULL;
        }
        return binarySearchLastIndexFromNonEmpty(header, startIndex);
    }

    /**
     * Returns the last index with a non-empty header like {@link #binarySearchLastIndex(DynamicMapping, long)}, given
     * an index known to have a non-empty header, for instance one whose header could not be claimed.
     */
    public static long binarySearchLastIndexFromNonEmpty(final DynamicMapping header, final long nonEmptyIndex) {
        assert validIndex(nonEmptyIndex) : "nonEmptyIndex is invalid";
        long lowIndex = nonEmptyIndex;
        long highIndex = Index.NULL;

        //1) find low + high
        while (highIndex == Index.NULL && lowIndex < Index.MAX) {
            long increment = 1L;
            do {
                if (highIndex != Index.NULL) {
                    lowIndex = highIndex;
                }
                highIndex = lowIndex + increment;
                if (increment <= 0 || highIndex < 0 || highIndex > Index.MAX) {
                    highIndex = Index.NULL;
                    break;
                }
                increment <<= 1;
            } while (NULL_HEADER != probeHeader(header, highIndex));
        }

        //2) find middle
        if (highIndex != Index.NULL) {
            while (lowIndex + 1L < highIndex) {
                final long midIndex = mid(lowIndex, highIndex);
                if (NULL_HEADER != probeHeader(header, midIndex)) {
                    lowIndex = midIndex;
                } else {
                    highIndex = midIndex;
                }
            }
        }
        return lowIndex;
    }
}
