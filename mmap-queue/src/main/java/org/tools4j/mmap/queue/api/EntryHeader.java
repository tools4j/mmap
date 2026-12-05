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
package org.tools4j.mmap.queue.api;

/**
 * The header of a queue entry: its index, and the checksum of its data. An entry is stored in the payload file of its
 * appender as an 8-byte header, {@link #HEADER_LENGTH}, followed by the entry data: the data length (4 bytes) and the
 * stored checksum (4 bytes). Entries start at payload positions that are a multiple of 8, so the entry data is 8-byte
 * aligned.
 * <p>
 * Pollers pass the header of the polled entry to {@link EntryHandler#onEntry(EntryHeader, org.tools4j.mmap.core.buffer.MemoryBuffer, int, int) onEntry(..)},
 * and the {@link Entry} of entry readers and iterators is also its header. Like the entry's buffer, the header is valid
 * only during that call, or until the reader or iterator moves to another entry or is closed; afterwards it accesses
 * another entry, or none.
 *
 * @see org.tools4j.mmap.core.buffer.Checksums
 */
public interface EntryHeader {
    /**
     * The length of the header stored before the entry data in bytes, 8: the data length and the stored checksum,
     * 4 bytes each.
     */
    int HEADER_LENGTH = Long.BYTES;

    /**
     * Returns the entry index.
     *
     * @return entry index, non-negative for existing entries
     */
    long index();

    /**
     * Returns the checksum stored with the entry when it was appended, if checksums are enabled, and zero otherwise:
     * the CRC-32C of the entry data, starting from the data length and continued with the entry index, so that it also
     * covers the length and the index, and is never zero, also for an entry without data. The index is not stored with
     * the entry, so the checksum stays valid if the entry is moved to another position.
     *
     * @return the checksum stored with the entry, or zero if checksums are not enabled or there is no entry
     * @see #computeChecksum()
     */
    int storedChecksum();

    /**
     * Computes the checksum of the entry as stored now, as the appender computed the
     * {@linkplain #storedChecksum() stored checksum}. It is equal to the stored checksum if checksums are enabled and
     * the entry is intact; a difference means the entry is corrupt, for instance because the entry was appended but
     * not yet synced to disk when the machine crashed, leaving its data length and checksum zero.
     * <p>
     * Computing the checksum reads all entry data, using the JVM's CRC intrinsics.
     *
     * @return the computed checksum of the entry data, or zero if checksums are not enabled, there is no entry or its
     *         stored data length is invalid
     */
    int computeChecksum();
}
