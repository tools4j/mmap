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

import org.tools4j.mmap.queue.config.QueueLayoutConfig;
import org.tools4j.mmap.queue.config.SyncMode;

import java.io.File;

import static org.tools4j.mmap.queue.config.QueueConfigurations.HEADER_REGION_SIZE_PROPERTY;
import static org.tools4j.mmap.queue.config.QueueConfigurations.MAX_HEADER_FILE_SIZE_PROPERTY;
import static org.tools4j.mmap.queue.config.QueueConfigurations.MAX_PAYLOAD_FILE_SIZE_PROPERTY;
import static org.tools4j.mmap.queue.config.QueueConfigurations.MIN_HEADER_FILE_SIZE_PROPERTY;
import static org.tools4j.mmap.queue.config.QueueConfigurations.MIN_PAYLOAD_FILE_SIZE_PROPERTY;
import static org.tools4j.mmap.queue.config.QueueConfigurations.PAYLOAD_OVERLAP_SIZE_PROPERTY;
import static org.tools4j.mmap.queue.config.QueueConfigurations.PAYLOAD_REGION_SIZE_PROPERTY;
import static org.tools4j.mmap.queue.config.QueueConfigurations.SYNC_MODE_PROPERTY;
import static org.tools4j.mmap.queue.config.QueueLayoutConfig.PAYLOAD_OVERLAP_SIZE_AUTO;

/**
 * Validations of queue configuration values.
 */
public enum QueueValidations {
    ;
    /** The max number of appenders of a queue, as many as appender IDs fit into a header */
    public static final int MAX_APPENDERS = Headers.MAX_APPENDERS;

    /**
     * The granularity of the payload overlap size, independent of the OS page size, so that a queue can be opened on
     * systems with larger pages; mappings need not be a multiple of the page size in length.
     */
    public static final int PAYLOAD_OVERLAP_SIZE_GRANULARITY = 4096;

    private static final String MULTIPLE = "a multiple";
    private static final String ZERO_OR_MULTIPLE = "0 or a multiple";

    public static void validateSyncInterval(final long syncIntervalNanos) {
        if (syncIntervalNanos < 0) {
            throw new IllegalArgumentException("Sync interval must not be negative but was " + syncIntervalNanos +
                    " nanoseconds");
        }
    }

    public static void validateActiveWindowSyncInterval(final long activeWindowSyncIntervalNanos) {
        if (activeWindowSyncIntervalNanos < 0) {
            throw new IllegalArgumentException("Active window sync interval must not be negative but was " +
                    activeWindowSyncIntervalNanos + " nanoseconds");
        }
    }

    public static void validateActiveWindowSize(final int activeWindowSize) {
        final int headerBlockLength = Headers.BIJECTION_BLOCK_SIZE * Headers.HEADER_LENGTH;
        if (activeWindowSize < headerBlockLength || Integer.bitCount(activeWindowSize) != 1) {
            throw new IllegalArgumentException("Active window size must be a power of two of at least 4096 but was " +
                    activeWindowSize);
        }
    }

    public static void validateMaxSyncLag(final long maxSyncLagNanos) {
        if (maxSyncLagNanos < 0) {
            throw new IllegalArgumentException("Max sync lag must not be negative but was " + maxSyncLagNanos +
                    " nanoseconds");
        }
    }

    public static void validateMaxSyncRoundTime(final long maxSyncRoundTimeNanos) {
        if (maxSyncRoundTimeNanos < 0) {
            throw new IllegalArgumentException("Max sync round time must not be negative but was " +
                    maxSyncRoundTimeNanos + " nanoseconds");
        }
    }

    /** Validates a configured payload overlap size, which may be {@link QueueLayoutConfig#PAYLOAD_OVERLAP_SIZE_AUTO} */
    public static void validatePayloadOverlapSize(final int payloadOverlapSize) {
        if (payloadOverlapSize != PAYLOAD_OVERLAP_SIZE_AUTO) {
            validateChosenPayloadOverlapSize(payloadOverlapSize);
        }
    }

    /** Validates the payload overlap size of a layout relative to its payload region size, expected to be valid */
    public static void validatePayloadOverlapSize(final int payloadRegionSize, final int payloadOverlapSize) {
        validateChosenPayloadOverlapSize(payloadOverlapSize);
        if (payloadOverlapSize > payloadRegionSize) {
            throw new IllegalArgumentException("Payload overlap size must be at most payload region size " +
                    payloadRegionSize + " but was " + payloadOverlapSize);
        }
    }

    /**
     * Validates the payload overlap size chosen for a queue to create relative to its payload region size.
     *
     * @param payloadRegionSize  the payload region size, expected to be valid
     * @param payloadOverlapSize the payload overlap size, configured or chosen
     * @param chosen             true if chosen for {@link QueueLayoutConfig#PAYLOAD_OVERLAP_SIZE_AUTO}, false if
     *                           configured
     * @param directory          the queue directory
     * @throws IllegalArgumentException if the payload overlap size is greater than the payload region size
     */
    public static void validatePayloadOverlapSize(final int payloadRegionSize,
                                                  final int payloadOverlapSize,
                                                  final boolean chosen,
                                                  final File directory) {
        if (payloadOverlapSize > payloadRegionSize) {
            throw new IllegalArgumentException("Payload overlap size " + payloadOverlapSize + " of queue '" +
                    directory.getAbsolutePath() + "' is greater than the payload region size " + payloadRegionSize +
                    (chosen ? ", chosen as it is not configured; configure one, or set " +
                            PAYLOAD_OVERLAP_SIZE_PROPERTY + " for all queues not configuring one, to at most " :
                            "; configure one of at most ") + payloadRegionSize);
        }
    }

    /** Validates a payload overlap size other than {@link QueueLayoutConfig#PAYLOAD_OVERLAP_SIZE_AUTO} */
    public static void validateChosenPayloadOverlapSize(final int payloadOverlapSize) {
        if (payloadOverlapSize < 0 || payloadOverlapSize % PAYLOAD_OVERLAP_SIZE_GRANULARITY != 0) {
            throw new IllegalArgumentException("Payload overlap size must be a non-negative multiple of " +
                    PAYLOAD_OVERLAP_SIZE_GRANULARITY + " but was " + payloadOverlapSize);
        }
    }

    /**
     * Validates the layout of a queue created on {@code hugetlbfs}: the queue cannot sync, as the file system is in
     * memory, and its region, overlap and file sizes must be multiples of the huge page size.
     *
     * @param layout       the layout to create, sync and checksum modes resolved
     * @param directory    the queue directory
     * @param hugePageSize the huge page size of the file system of the directory, 0 if not {@code hugetlbfs}, which
     *                     validates nothing
     * @throws IllegalArgumentException if the queue cannot be created with this layout on {@code hugetlbfs}
     */
    public static void validateHugePageLayout(final QueueLayoutConfig layout,
                                              final File directory,
                                              final long hugePageSize) {
        validateHugePageLayout(layout, directory, hugePageSize, false);
    }

    /**
     * Validates the stored layout of an existing queue on {@code hugetlbfs}, for instance of a queue copied there, as
     * {@link #validateHugePageLayout(QueueLayoutConfig, File, long)} does for a queue created there.
     *
     * @param layout       the stored layout
     * @param directory    the queue directory
     * @param hugePageSize the huge page size of the file system of the directory, 0 if not {@code hugetlbfs}, which
     *                     validates nothing
     * @throws IllegalArgumentException if the queue cannot be used with this layout on {@code hugetlbfs}
     */
    public static void validateStoredHugePageLayout(final QueueLayoutConfig layout,
                                                    final File directory,
                                                    final long hugePageSize) {
        validateHugePageLayout(layout, directory, hugePageSize, true);
    }

    private static void validateHugePageLayout(final QueueLayoutConfig layout,
                                               final File directory,
                                               final long hugePageSize,
                                               final boolean stored) {
        if (hugePageSize == 0) {
            return;
        }
        if (layout.syncMode() == SyncMode.ON) {
            throw new IllegalArgumentException("Sync mode ON of queue '" + directory.getAbsolutePath() + "' is not " +
                    "supported on hugetlbfs, a file system in memory; " + remedy(stored, SYNC_MODE_PROPERTY,
                    "AUTO or OFF"));
        }
        validateHugePageMultiple("Header region size", layout.headerRegionSize(), HEADER_REGION_SIZE_PROPERTY,
                MULTIPLE, directory, hugePageSize, stored);
        validateHugePageMultiple("Payload region size", layout.payloadRegionSize(), PAYLOAD_REGION_SIZE_PROPERTY,
                MULTIPLE, directory, hugePageSize, stored);
        validateHugePageMultiple("Payload overlap size", layout.payloadOverlapSize(), "the payload overlap size",
                ZERO_OR_MULTIPLE, directory, hugePageSize, stored);
        validateHugePageMultiple("Min header file size", layout.minHeaderFileSize(), MIN_HEADER_FILE_SIZE_PROPERTY,
                MULTIPLE, directory, hugePageSize, stored);
        validateHugePageMultiple("Max header file size", layout.maxHeaderFileSize(), MAX_HEADER_FILE_SIZE_PROPERTY,
                MULTIPLE, directory, hugePageSize, stored);
        validateHugePageMultiple("Min payload file size", layout.minPayloadFileSize(),
                MIN_PAYLOAD_FILE_SIZE_PROPERTY, MULTIPLE, directory, hugePageSize, stored);
        validateHugePageMultiple("Max payload file size", layout.maxPayloadFileSize(),
                MAX_PAYLOAD_FILE_SIZE_PROPERTY, MULTIPLE, directory, hugePageSize, stored);
    }

    private static void validateHugePageMultiple(final String name,
                                                 final long size,
                                                 final String property,
                                                 final String allowed,
                                                 final File directory,
                                                 final long hugePageSize,
                                                 final boolean stored) {
        if (size % hugePageSize != 0) {
            throw new IllegalArgumentException(name + " " + size + " of queue '" + directory.getAbsolutePath() +
                    "' is not a multiple of the huge page size " + hugePageSize + " of hugetlbfs; " +
                    remedy(stored, property, allowed));
        }
    }

    private static String remedy(final boolean stored, final String property, final String allowed) {
        return stored ? "the queue was created elsewhere: copy it with a layout for hugetlbfs through " +
                "QueueAdmin.copyTo(..)" : "set " + property + " to " + allowed;
    }

    public static void validateAppendingCapacity(final int appendingCapacity) {
        if (appendingCapacity < 0) {
            throw new IllegalArgumentException("Appending capacity must not be negative but was " +
                    appendingCapacity);
        }
    }

    /**
     * Validates the max appenders of a queue, the max appender IDs acquired by a queue instance.
     *
     * @param maxAppenders the max appenders
     * @throws IllegalArgumentException if max appenders is not in {@code [1, 256]}
     */
    public static void validateMaxAppenders(final int maxAppenders) {
        if (maxAppenders < 1 || maxAppenders > MAX_APPENDERS) {
            throw new IllegalArgumentException("Max appenders must be in [1, " + MAX_APPENDERS + "] but was " +
                    maxAppenders);
        }
    }
}
