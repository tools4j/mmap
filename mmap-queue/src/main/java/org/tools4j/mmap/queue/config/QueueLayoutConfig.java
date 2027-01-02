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
package org.tools4j.mmap.queue.config;

import org.tools4j.mmap.queue.api.EntryHeader;

/**
 * Configuration of the queue layout, consisting of the settings that must be the same for all appenders and readers of
 * a queue. The queue layout is defined when the queue is created and is stored with the queue; when opening an existing
 * queue, the stored layout is used instead of the configured one.
 */
public interface QueueLayoutConfig {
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
     * Returns whether every payload region is mapped together with the next one, a window of twice the payload region
     * size, so that entries may reach into the next region, defining the
     * {@linkplain #maxEntryLength() max entry length}.
     *
     * @return true if payload regions are mapped with the next one
     */
    boolean payloadOverlap();

    /**
     * Returns the max entry length: an entry is stored as an 8-byte
     * {@linkplain org.tools4j.mmap.queue.api.EntryHeader entry header} followed by its data, starting at a payload
     * position that is a multiple of 8, so that the data is 8-byte aligned.
     * <p>
     * With {@linkplain #payloadOverlap() payload overlap}, it is the payload region size, and an entry of up to this
     * length fits at every position, reaching into the next region if needed, and where supported into the next
     * rolled payload file; only near the end of a payload file that is not continued, an entry not fitting before the
     * end starts in the next file. Without payload overlap, it is the payload region size minus the 8-byte header, and
     * an entry not fitting at the next position starts at the next payload region, leaving the rest of the current
     * region unused.
     *
     * @return the max entry length in bytes
     */
    default int maxEntryLength() {
        return payloadOverlap() ? payloadRegionSize() : payloadRegionSize() - EntryHeader.HEADER_LENGTH;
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
