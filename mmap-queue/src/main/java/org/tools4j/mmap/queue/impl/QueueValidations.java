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

import org.tools4j.mmap.mapping.impl.MappingValidations;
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
    /**
     * The largest huge page size supported for queue payloads: a payload mapping, region and overlap of at least a
     * huge page each, must be shorter than 2 GB
     */
    public static final long MAX_PAYLOAD_HUGE_PAGE_SIZE = 512 * 1024 * 1024;

    public static void validateSyncInterval(final long syncIntervalNanos) {
        if (syncIntervalNanos < 0) {
            throw new IllegalArgumentException("Sync interval must not be negative but was " + syncIntervalNanos +
                    " nanoseconds");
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

    public static void validatePayloadOverlapSize(final int payloadOverlapSize) {
        if (payloadOverlapSize <= 0 || payloadOverlapSize % PAYLOAD_OVERLAP_SIZE_GRANULARITY != 0) {
            throw new IllegalArgumentException("Payload overlap size must be a positive multiple of " +
                    PAYLOAD_OVERLAP_SIZE_GRANULARITY + " but was " + payloadOverlapSize);
        }
    }

    /** Validates the payload overlap size relative to the payload region size, which is expected to be valid */
    public static void validatePayloadOverlapSize(final int payloadRegionSize, final int payloadOverlapSize) {
        validatePayloadOverlapSize(payloadOverlapSize);
        MappingValidations.validateOverlapSize(payloadRegionSize, payloadOverlapSize);
    }

    /**
     * Validates the layout of a queue created on {@code hugetlbfs}: the queue cannot sync, as the file system is in
     * memory, and its region, overlap and file sizes must be multiples of the huge page size; queue payloads support
     * huge pages of up to {@value #MAX_PAYLOAD_HUGE_PAGE_SIZE} bytes, as their overlap is at least one huge page and a
     * payload mapping, region and overlap, less than 2 GB.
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
        if (hugePageSize == 0) {
            return;
        }
        final String queue = "queue '" + directory.getAbsolutePath() + "'";
        if (layout.syncMode() == SyncMode.ON) {
            throw new IllegalArgumentException("Sync mode ON of " + queue + " is not supported on hugetlbfs, a " +
                    "file system in memory; set " + SYNC_MODE_PROPERTY + " to AUTO or OFF");
        }
        if (hugePageSize > MAX_PAYLOAD_HUGE_PAGE_SIZE) {
            throw new IllegalArgumentException("Huge page size " + hugePageSize + " of hugetlbfs is not supported " +
                    "for " + queue + ", at most " + MAX_PAYLOAD_HUGE_PAGE_SIZE + " for queue payloads");
        }
        validateHugePageMultiple("Header region size", layout.headerRegionSize(), HEADER_REGION_SIZE_PROPERTY,
                queue, hugePageSize);
        validateHugePageMultiple("Payload region size", layout.payloadRegionSize(), PAYLOAD_REGION_SIZE_PROPERTY,
                queue, hugePageSize);
        validateHugePageMultiple("Payload overlap size", layout.payloadOverlapSize(), PAYLOAD_OVERLAP_SIZE_PROPERTY,
                queue, hugePageSize);
        validateHugePageMultiple("Min header file size", layout.minHeaderFileSize(), MIN_HEADER_FILE_SIZE_PROPERTY,
                queue, hugePageSize);
        validateHugePageMultiple("Max header file size", layout.maxHeaderFileSize(), MAX_HEADER_FILE_SIZE_PROPERTY,
                queue, hugePageSize);
        validateHugePageMultiple("Min payload file size", layout.minPayloadFileSize(),
                MIN_PAYLOAD_FILE_SIZE_PROPERTY, queue, hugePageSize);
        validateHugePageMultiple("Max payload file size", layout.maxPayloadFileSize(),
                MAX_PAYLOAD_FILE_SIZE_PROPERTY, queue, hugePageSize);
    }

    private static void validateHugePageMultiple(final String name,
                                                 final long size,
                                                 final String property,
                                                 final String queue,
                                                 final long hugePageSize) {
        if (size % hugePageSize != 0) {
            throw new IllegalArgumentException(name + " " + size + " of " + queue + " is not a multiple of the " +
                    "huge page size " + hugePageSize + " of hugetlbfs; set " + property + " to a multiple");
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
