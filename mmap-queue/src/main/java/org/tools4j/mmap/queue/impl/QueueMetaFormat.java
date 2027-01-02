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
package org.tools4j.mmap.queue.impl;

import org.tools4j.mmap.core.buffer.Checksums;
import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;
import org.tools4j.mmap.queue.config.ChecksumMode;
import org.tools4j.mmap.queue.config.QueueLayoutConfig;
import org.tools4j.mmap.queue.config.SyncMode;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

import static org.tools4j.mmap.queue.impl.QueueMetaFlag.CHECKSUMS;
import static org.tools4j.mmap.queue.impl.QueueMetaFlag.EXPAND_HEADER_FILE;
import static org.tools4j.mmap.queue.impl.QueueMetaFlag.EXPAND_PAYLOAD_FILES;
import static org.tools4j.mmap.queue.impl.QueueMetaFlag.PAYLOAD_OVERLAP;
import static org.tools4j.mmap.queue.impl.QueueMetaFlag.ROLL_HEADER_FILE;
import static org.tools4j.mmap.queue.impl.QueueMetaFlag.ROLL_PAYLOAD_FILES;
import static org.tools4j.mmap.queue.impl.QueueMetaFlag.SYNC;

/**
 * The format of the {@linkplain QueueMetaFile queue meta file}: accesses its fields in a buffer of {@value #LENGTH}
 * bytes, a mapping of the file or a copy of its bytes; knows the byte layout only, not the file, its locks or its
 * validation. The bytes are little-endian; format version {@value #VERSION} has the following layout:
 * <pre>
 *     offset  size  field
 *          0     8  magic, the ASCII bytes "t4jmmapq"
 *          8     4  format version
 *         12     4  flags, see {@link QueueMetaFlag}: bit 0 expand header file, bit 1 expand payload files, bit 2
 *                   roll header file, bit 3 roll payload files, bit 4 sync, bit 5 checksums, bit 6 payload
 *                   overlap, bit 30 compacting, bit 31 repairing; other bits zero
 *         16     4  header region size
 *         20     4  payload region size
 *         24     8  min header file size
 *         32     8  max header file size
 *         40     8  min payload file size
 *         48     8  max payload file size
 *         56     4  reserved, zero
 *         60     4  checksum, the CRC-32C of bytes 8 to 59: format version, flags and layout
 *         64    32  appender IDs in use, a bit per ID
 *         96    32  reserved, zero
 * </pre>
 * The format version also covers the layout of the other queue files, such as the header encoding and the
 * index-to-header-position bijection defined in {@link Headers}. Version 1 had no payload overlap, version 2 kept
 * the appender IDs in a file of their own, version 3 stored a payload overlap size instead of the payload overlap flag.
 */
final class QueueMetaFormat {
    static final int VERSION = 4;
    static final int LENGTH = 128;
    /** The ASCII bytes "t4jmmapq" read as a little-endian long */
    static final long MAGIC = ByteBuffer.wrap("t4jmmapq".getBytes(StandardCharsets.US_ASCII))
            .order(ByteOrder.LITTLE_ENDIAN).getLong();
    /** The magic number of a meta file that is incomplete, its creator not having written it yet */
    static final long NO_MAGIC = 0;
    /** The offset of the format version, just after the magic number */
    static final int VERSION_OFFSET = 8;
    /** The offset of the appender IDs, on the cache line after the layout */
    static final int APPENDER_IDS_OFFSET = 64;
    static final int APPENDER_IDS_LENGTH = Headers.MAX_APPENDERS / Byte.SIZE;

    private static final int MAGIC_OFFSET = 0;
    private static final int FLAGS_OFFSET = 12;
    private static final int HEADER_REGION_SIZE_OFFSET = 16;
    private static final int PAYLOAD_REGION_SIZE_OFFSET = 20;
    private static final int MIN_HEADER_FILE_SIZE_OFFSET = 24;
    private static final int MAX_HEADER_FILE_SIZE_OFFSET = 32;
    private static final int MIN_PAYLOAD_FILE_SIZE_OFFSET = 40;
    private static final int MAX_PAYLOAD_FILE_SIZE_OFFSET = 48;
    private static final int RESERVED_OFFSET = 56;
    private static final int CHECKSUM_OFFSET = 60;

    private final MutableMemoryBuffer buffer;
    private final MutableMemoryBuffer appenderIds;

    /**
     * Creates the format over the given buffer of at least {@value #LENGTH} bytes.
     *
     * @param buffer the buffer, a mapping of the meta file or a copy of its bytes
     * @throws IllegalArgumentException if the buffer is too small
     */
    QueueMetaFormat(final MutableMemoryBuffer buffer) {
        if (buffer.capacity() < LENGTH) {
            throw new IllegalArgumentException("Buffer of capacity " + buffer.capacity() + " is too small for a " +
                    "queue meta file of " + LENGTH + " bytes");
        }
        this.buffer = buffer;
        this.appenderIds = MemoryBuffers.slice(buffer, APPENDER_IDS_OFFSET, APPENDER_IDS_LENGTH);
    }

    long magic() {
        return buffer.getLong(MAGIC_OFFSET);
    }

    void putMagic() {
        //plain write is sufficient: releasing and taking the open lock orders it before the readers' reads
        buffer.putLong(MAGIC_OFFSET, MAGIC);
    }

    int version() {
        return buffer.getInt(VERSION_OFFSET);
    }

    int flags() {
        return buffer.getInt(FLAGS_OFFSET);
    }

    boolean isSet(final QueueMetaFlag flag) {
        return flag.isSet(flags());
    }

    /**
     * Returns the layout stored in the fields; the format is expected to be valid.
     *
     * @return the layout, with sync and checksum modes resolved
     */
    QueueLayoutConfig layout() {
        final int flags = flags();
        return new QueueLayoutConfigImpl(
                buffer.getInt(HEADER_REGION_SIZE_OFFSET),
                buffer.getInt(PAYLOAD_REGION_SIZE_OFFSET),
                PAYLOAD_OVERLAP.isSet(flags),
                buffer.getLong(MIN_HEADER_FILE_SIZE_OFFSET),
                buffer.getLong(MAX_HEADER_FILE_SIZE_OFFSET),
                buffer.getLong(MIN_PAYLOAD_FILE_SIZE_OFFSET),
                buffer.getLong(MAX_PAYLOAD_FILE_SIZE_OFFSET),
                EXPAND_HEADER_FILE.isSet(flags),
                EXPAND_PAYLOAD_FILES.isSet(flags),
                ROLL_HEADER_FILE.isSet(flags),
                ROLL_PAYLOAD_FILES.isSet(flags),
                SYNC.isSet(flags) ? SyncMode.ON : SyncMode.OFF,
                CHECKSUMS.isSet(flags) ? ChecksumMode.ON : ChecksumMode.OFF);
    }

    boolean isChecksumValid() {
        return buffer.getInt(CHECKSUM_OFFSET) == checksum();
    }

    private int checksum() {
        return Checksums.crc32c(buffer, VERSION_OFFSET, CHECKSUM_OFFSET - VERSION_OFFSET);
    }

    /**
     * Writes the format version and the given layout to the fields with its layout flags, plus the given flags of a
     * change in progress, clearing any others, then the checksum over them; the magic number is not written.
     *
     * @param layout       the layout, with sync and checksum modes resolved
     * @param changeFlags  the flags of a change in progress to set, or zero for none
     */
    void putLayout(final QueueLayoutConfig layout, final int changeFlags) {
        assert (changeFlags & QueueMetaFlag.LAYOUT_MASK) == 0;
        buffer.putInt(VERSION_OFFSET, VERSION);
        buffer.putInt(FLAGS_OFFSET, QueueMetaFlag.layoutFlags(layout) | changeFlags);
        buffer.putInt(HEADER_REGION_SIZE_OFFSET, layout.headerRegionSize());
        buffer.putInt(PAYLOAD_REGION_SIZE_OFFSET, layout.payloadRegionSize());
        buffer.putLong(MIN_HEADER_FILE_SIZE_OFFSET, layout.minHeaderFileSize());
        buffer.putLong(MAX_HEADER_FILE_SIZE_OFFSET, layout.maxHeaderFileSize());
        buffer.putLong(MIN_PAYLOAD_FILE_SIZE_OFFSET, layout.minPayloadFileSize());
        buffer.putLong(MAX_PAYLOAD_FILE_SIZE_OFFSET, layout.maxPayloadFileSize());
        buffer.putInt(RESERVED_OFFSET, 0);
        buffer.putInt(CHECKSUM_OFFSET, checksum());
    }

    /**
     * Returns the bytes of the appender IDs in use, a bit per ID, for an
     * {@link org.tools4j.mmap.core.concurrent.AtomicIdBitSet}.
     *
     * @return the buffer of {@value #APPENDER_IDS_LENGTH} bytes, a slice of the buffer
     */
    MutableMemoryBuffer appenderIds() {
        return appenderIds;
    }
}
