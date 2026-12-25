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
package org.tools4j.mmap.queue.config;

import org.tools4j.mmap.mapping.config.MappingConfig;
import org.tools4j.mmap.queue.api.EntryHeader;

/**
 * Configuration of the queue layout, consisting of the settings that must be the same for all appenders and readers of
 * a queue. The queue layout is defined when the queue is created and is stored with the queue; when opening an existing
 * queue, the stored layout is used instead of the configured one.
 */
public interface QueueLayoutConfig {
    /**
     * The {@linkplain #payloadOverlapSize() payload overlap size} of a configuration that does not set it: chosen by
     * the file system when the queue is created, 0 on {@code hugetlbfs} and
     * {@link QueueConfigurations#defaultPayloadOverlapSize()} elsewhere, 64 KB unless system property
     * {@value QueueConfigurations#PAYLOAD_OVERLAP_SIZE_PROPERTY} or
     * {@value org.tools4j.mmap.mapping.config.MappingConfigurations#OVERLAP_SIZE_PROPERTY} is set. The layout of a
     * queue never has it.
     */
    int PAYLOAD_OVERLAP_SIZE_AUTO = MappingConfig.OVERLAP_SIZE_AUTO;

    /**
     * Returns the minimum header file size, and increment size if the header file is expanded.
     *
     * @return the minimum header file size in bytes, zero for region-sized increments
     */
    long minHeaderFileSize();

    /**
     * Returns the maximum header file size, the size at which the header file is rolled if file rolling is used.
     *
     * @return the maximum header file size in bytes
     */
    long maxHeaderFileSize();

    /**
     * Returns the minimum payload file size, and increment size if payload files are expanded.
     *
     * @return the minimum payload file size in bytes, zero for region-sized increments
     */
    long minPayloadFileSize();

    /**
     * Returns the maximum payload file size, the size at which payload files are rolled if file rolling is used.
     *
     * @return the maximum payload file size in bytes
     */
    long maxPayloadFileSize();

    /**
     * Returns the header region size, the size of the header file blocks mapped into memory.
     *
     * @return the header region size in bytes
     */
    int headerRegionSize();

    /**
     * Returns the payload region size, the size of the payload file blocks mapped into memory.
     *
     * @return the payload region size in bytes
     */
    int payloadRegionSize();

    /**
     * Returns the payload overlap size, the number of bytes mapped beyond the end of every payload region, which
     * defines the {@linkplain #safeEntryLength() safe entry length}. Payload files are physically larger than the max
     * payload file size by the overlap size.
     * <p>
     * The overlap size is a multiple of 4096 rather than of the page size, so that a queue moves between systems with
     * different page sizes; on systems with larger pages, an overlap that is not a page multiple only maps some unused
     * address space. It is no greater than the payload region size, and on {@code hugetlbfs} 0 or a multiple of the
     * huge page size; opening a queue fails with a configuration that does not meet this, also if the queue exists
     * and its stored layout is used instead.
     *
     * @return the payload overlap size in bytes, a non-negative multiple of 4096, or
     *         {@link #PAYLOAD_OVERLAP_SIZE_AUTO} for a configuration that leaves it to the file system
     */
    int payloadOverlapSize();

    /**
     * Returns the safe entry length, equal to the payload overlap size: an entry is stored as an 8-byte
     * {@linkplain org.tools4j.mmap.queue.api.EntryHeader entry header} followed by its data, starting at a payload
     * position that is a multiple of 8, where the overlap plus 8 bytes are always accessible in one piece from the
     * region the position lies in, also across a region end or the max payload file size; so an entry of up to the safe
     * entry length fits at every position. It is the default capacity of
     * {@link org.tools4j.mmap.queue.api.Appender#appending()} if positive; with a payload overlap size of zero, any
     * entry may start at the next payload region.
     * <p>
     * The entry data starts right after the header, so it is 8-byte aligned. A configuration with
     * {@link #PAYLOAD_OVERLAP_SIZE_AUTO} counts the overlap as 0; the layout of the queue gives the safe entry length
     * of the overlap chosen.
     *
     * @return the safe entry length in bytes, equal to the payload overlap size
     */
    default int safeEntryLength() {
        return Math.max(payloadOverlapSize(), 0) + Long.BYTES - EntryHeader.HEADER_LENGTH;
    }

    /**
     * Returns the max entry length, the payload region size plus the payload overlap size minus the 8-byte
     * {@linkplain org.tools4j.mmap.queue.api.EntryHeader entry header}: the length of an entry starting at a payload
     * region start. An entry longer than the
     * {@linkplain #safeEntryLength() safe entry length} that does not fit at the next payload position starts at the
     * next payload region instead, leaving the rest of the current region unused. A configuration with
     * {@link #PAYLOAD_OVERLAP_SIZE_AUTO} counts the overlap as 0; the layout of the queue gives the max entry length
     * of the overlap chosen.
     *
     * @return the max entry length in bytes, the payload region size plus the payload overlap size minus 8
     */
    default int maxEntryLength() {
        return payloadRegionSize() + Math.max(payloadOverlapSize(), 0) - EntryHeader.HEADER_LENGTH;
    }

    /**
     * Returns true if the header file is expanded as needed, and false if it is created with maximum size.
     *
     * @return true if the header file is expanded
     */
    boolean expandHeaderFile();

    /**
     * Returns true if payload files are expanded as needed, and false if they are created with maximum size.
     *
     * @return true if payload files are expanded
     */
    boolean expandPayloadFiles();

    /**
     * Returns true if the header file is rolled when it reaches the maximum header file size.
     *
     * @return true if the header file is rolled
     */
    boolean rollHeaderFile();

    /**
     * Returns true if payload files are rolled when they reach the maximum payload file size.
     *
     * @return true if payload files are rolled
     */
    boolean rollPayloadFiles();

    /**
     * Returns whether the queue syncs its entries to disk. In the layout of an existing queue it is
     * {@link SyncMode#ON ON} or {@link SyncMode#OFF OFF}, as {@link SyncMode#AUTO AUTO} is resolved when the queue is
     * created, from the type of the file system of the queue directory.
     *
     * @return the sync mode
     */
    SyncMode syncMode();

    /**
     * Returns whether appenders store a checksum with each entry. In the layout of an existing queue it is
     * {@link ChecksumMode#ON ON} or {@link ChecksumMode#OFF OFF}, as {@link ChecksumMode#AUTO AUTO} is resolved when
     * the queue is created.
     *
     * @return the checksum mode
     */
    ChecksumMode checksumMode();
}
