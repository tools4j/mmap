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

import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.mapping.api.ReadWriteOpenMode;
import org.tools4j.mmap.queue.config.ChecksumMode;
import org.tools4j.mmap.queue.config.QueueLayoutConfig;
import org.tools4j.mmap.queue.config.SyncMode;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;

/**
 * Reads and writes the queue meta file, which stores the {@link QueueLayoutConfig queue layout}. The file is
 * binary, little-endian, and starts with a magic number and a format version; version 2 has the following layout:
 * <pre>
 *     offset  size  field
 *          0     8  magic, the ASCII bytes "t4jmmapq"
 *          8     4  format version
 *         12     4  flags: bit 0 expand header file, bit 1 expand payload files, bit 2 roll header file,
 *                   bit 3 roll payload files, bit 4 sync, bit 5 checksums, bit 30 compacting, bit 31
 *                   repairing; other bits zero
 *         16     4  header region size
 *         20     4  payload region size
 *         24     8  min header file size
 *         32     8  max header file size
 *         40     8  min payload file size
 *         48     8  max payload file size
 *         56     4  payload overlap size
 *         60     4  reserved, zero
 * </pre>
 * The format version also covers the layout of the other queue files, such as the header encoding and the
 * index-to-header-position bijection defined in {@link Headers}. Version 1 had no payload overlap, and is not
 * supported.
 * <p>
 * The meta file holds data only: it is written while the {@linkplain QueueOpenLock open lock} of the queue is held
 * exclusively, and read while it is held shared. The magic number is written last, so that a meta file without magic
 * number is incomplete, for instance because its creator crashed, and is treated as if the queue did not exist, unless
 * it is longer than a meta file, which makes it a foreign file.
 * <p>
 * The compacting and repairing flags are not part of the layout: they are set while a compaction replaces the queue
 * files, and while a repair moves entries, so that the queue cannot be opened, also by library versions not knowing
 * the flags, until the compaction or repair is complete. They are mutually exclusive: setting one rewrites the flags
 * without the other.
 */
enum QueueMetaFile {
    ;
    static final int VERSION = 2;
    static final int LENGTH = 64;

    /** The ASCII bytes "t4jmmapq" read as a little-endian long */
    private static final long MAGIC = ByteBuffer.wrap("t4jmmapq".getBytes(StandardCharsets.US_ASCII))
            .order(ByteOrder.LITTLE_ENDIAN).getLong();
    private static final long NO_MAGIC = 0;
    private static final int VERSION_OFFSET = 8;
    private static final int FLAGS_OFFSET = 12;
    private static final int HEADER_REGION_SIZE_OFFSET = 16;
    private static final int PAYLOAD_REGION_SIZE_OFFSET = 20;
    private static final int MIN_HEADER_FILE_SIZE_OFFSET = 24;
    private static final int MAX_HEADER_FILE_SIZE_OFFSET = 32;
    private static final int MIN_PAYLOAD_FILE_SIZE_OFFSET = 40;
    private static final int MAX_PAYLOAD_FILE_SIZE_OFFSET = 48;
    private static final int PAYLOAD_OVERLAP_SIZE_OFFSET = 56;
    static final int EXPAND_HEADER_FILE_FLAG = 1;
    static final int EXPAND_PAYLOAD_FILES_FLAG = 1 << 1;
    static final int ROLL_HEADER_FILE_FLAG = 1 << 2;
    static final int ROLL_PAYLOAD_FILES_FLAG = 1 << 3;
    static final int SYNC_FLAG = 1 << 4;
    static final int CHECKSUMS_FLAG = 1 << 5;
    static final int ALL_FLAGS = (CHECKSUMS_FLAG << 1) - 1;
    private static final int COMPACTING_FLAG = 1 << 30;
    private static final int REPAIRING_FLAG = 1 << 31;
    private static final int CHANGING_FLAGS = COMPACTING_FLAG | REPAIRING_FLAG;

    /**
     * Reads the queue layout from the meta file of the given queue files, if it exists and is complete.
     *
     * @param files the queue files
     * @return the queue layout, or null if the meta file does not exist or is incomplete
     * @throws IllegalStateException if the file is not a queue meta file, has an unsupported format version, or the
     *                               queue is being compacted
     */
    static QueueLayoutConfigImpl read(final QueueFiles files) {
        return read(files, false);
    }

    /**
     * Reads the queue layout from the meta file of the given queue files, if it exists and is complete, also while
     * the queue is being compacted.
     *
     * @param files      the queue files
     * @param changing true to read the layout also if the queue is being compacted or repaired
     * @return the queue layout, or null if the meta file does not exist or is incomplete
     * @throws IllegalStateException if the file is not a queue meta file, has an unsupported format version, or the
     *                               queue is being compacted or repaired and changing is false
     */
    static QueueLayoutConfigImpl read(final QueueFiles files, final boolean changing) {
        return read(files.metaFile(), files.openLockFile(), changing);
    }

    /**
     * Reads the queue layout from the given meta file, if it exists and is complete, holding the given open lock file
     * shared while reading.
     *
     * @param file         the meta file
     * @param openLockFile the open lock file of the queue
     * @param changing     true to read the layout also if the queue is being compacted or repaired
     * @return the queue layout, or null if the meta file does not exist or is incomplete
     * @throws IllegalStateException if the file is not a queue meta file, has an unsupported format version, the
     *                               queue is being compacted or repaired and changing is false, or the open lock
     *                               file is missing
     */
    static QueueLayoutConfigImpl read(final File file, final File openLockFile, final boolean changing) {
        if (!file.isFile()) {
            return null;
        }
        try (final QueueOpenLock ignored = QueueOpenLock.lockShared(openLockFile);
             final RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            return read(file, raf.getChannel(), changing);
        } catch (final IOException e) {
            throw new IllegalStateException("Reading queue meta file " + file + " failed: " + e, e);
        }
    }

    /**
     * Opens the meta file for writing as defined by the open mode, and returns the existing or newly written queue
     * layout; to be invoked while holding the {@linkplain QueueOpenLock open lock} exclusively.
     *
     * @param files           the queue files, all but the meta and lock files deleted under the open lock if the
     *                        queue is recreated
     * @param openMode        the open mode
     * @param layoutToCreate  the queue layout to write if the queue is created
     * @return the existing queue layout, or a snapshot of the given one if the queue was created
     * @throws IllegalArgumentException if the queue cannot be opened as defined by the open mode
     * @throws IllegalStateException if the file is not a queue meta file, or has an unsupported format version
     */
    static QueueLayoutConfig open(final QueueFiles files,
                                  final ReadWriteOpenMode openMode,
                                  final QueueLayoutConfig layoutToCreate) {
        final File file = files.metaFile();
        if (openMode == OpenMode.READ_WRITE && !file.isFile()) {
            throw new IllegalArgumentException("Queue does not exist: " + file.getAbsoluteFile().getParent());
        }
        try (final RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
            return openLocked(files, raf.getChannel(), openMode, layoutToCreate);
        } catch (final IOException e) {
            throw new IllegalStateException("Opening queue meta file " + file + " failed: " + e, e);
        }
    }

    private static QueueLayoutConfig openLocked(final QueueFiles files,
                                                final FileChannel channel,
                                                final ReadWriteOpenMode openMode,
                                                final QueueLayoutConfig layoutToCreate) throws IOException {
        final File file = files.metaFile();
        final QueueLayoutConfig existing = read(file, channel);
        switch (openMode) {
            case READ_WRITE -> {
                if (existing == null) {
                    throw new IllegalArgumentException("Queue does not exist: " + file.getAbsoluteFile().getParent());
                }
                return existing;
            }
            case CREATE -> {
                if (existing != null) {
                    throw new IllegalArgumentException("Queue already exists: " + file.getAbsoluteFile().getParent());
                }
            }
            case OPEN_OR_CREATE -> {
                if (existing != null) {
                    return existing;
                }
            }
            case RECREATE -> {
                channel.truncate(0);
                files.deleteAllButMetaFile();
            }
            default -> throw new IllegalArgumentException("Unsupported open mode: " + openMode);
        }
        final QueueLayoutConfig layout = QueueLayoutConfigImpl.of(layoutToCreate, file.getParentFile());
        files.createLockFiles();
        if (layout.syncMode() == SyncMode.ON) {
            QueueSyncFile.create(files.syncFile());
        }
        write(channel, layout);
        return layout;
    }

    /**
     * Reads the queue layout from the given channel of the meta file, while the caller holds the open lock.
     *
     * @param file    the meta file, used in exceptions
     * @param channel the channel of the meta file
     * @return the queue layout, or null if the file is incomplete
     * @throws IOException if reading fails
     * @throws IllegalStateException if the file is not a queue meta file, has an unsupported format version, or the
     *                               queue is being compacted
     */
    static QueueLayoutConfigImpl read(final File file, final FileChannel channel) throws IOException {
        return read(file, channel, false);
    }

    /**
     * Reads the queue layout from the given channel of the meta file, while the caller holds the open lock, also while
     * the queue is being compacted.
     *
     * @param file       the meta file, used in exceptions
     * @param channel    the channel of the meta file
     * @param changing true to read the layout also if the queue is being compacted or repaired
     * @return the queue layout, or null if the file is incomplete
     * @throws IOException if reading fails
     * @throws IllegalStateException if the file is not a queue meta file, has an unsupported format version, or the
     *                               queue is being compacted or repaired and changing is false
     */
    static QueueLayoutConfigImpl read(final File file, final FileChannel channel, final boolean changing)
            throws IOException {
        final long length = channel.size();
        final ByteBuffer buffer = ByteBuffer.allocate(LENGTH).order(ByteOrder.LITTLE_ENDIAN);
        int read;
        do {
            read = channel.read(buffer, buffer.position());
        } while (read >= 0 && buffer.hasRemaining());
        final long magic = buffer.getLong(0);//NOTE: bytes beyond the end of the file remain zero
        if (magic == NO_MAGIC && length <= LENGTH) {
            return null;
        }
        if (magic != MAGIC) {
            throw new IllegalStateException("Not a queue meta file: " + file);
        }
        if (length < VERSION_OFFSET + Integer.BYTES) {
            throw invalidLength(file, length);
        }
        final int version = buffer.getInt(VERSION_OFFSET);
        if (version != VERSION) {
            throw new IllegalStateException("Unsupported queue format version " + version + ", expected " +
                    VERSION + ": " + file);
        }
        if (length != LENGTH) {
            throw invalidLength(file, length);
        }
        final int flags = buffer.getInt(FLAGS_OFFSET);
        if ((flags & ~(ALL_FLAGS | CHANGING_FLAGS)) != 0) {
            throw new IllegalStateException("Unknown flags 0x" +
                    Integer.toHexString(flags & ~(ALL_FLAGS | CHANGING_FLAGS)) + " in queue meta file: " + file);
        }
        if (!changing && (flags & COMPACTING_FLAG) != 0) {
            throw new IllegalStateException("Queue '" + file.getAbsoluteFile().getParent() + "' is being compacted, " +
                    "or its compaction was interrupted: complete it with QueueAdmin.compact() or mmap-admin compact");
        }
        if (!changing && (flags & REPAIRING_FLAG) != 0) {
            throw new IllegalStateException("Queue '" + file.getAbsoluteFile().getParent() + "' is being repaired, " +
                    "or its repair was interrupted: complete it with QueueAdmin.repair(..) or mmap-admin repair");
        }
        return new QueueLayoutConfigImpl(
                buffer.getInt(HEADER_REGION_SIZE_OFFSET),
                buffer.getInt(PAYLOAD_REGION_SIZE_OFFSET),
                buffer.getInt(PAYLOAD_OVERLAP_SIZE_OFFSET),
                buffer.getLong(MIN_HEADER_FILE_SIZE_OFFSET),
                buffer.getLong(MAX_HEADER_FILE_SIZE_OFFSET),
                buffer.getLong(MIN_PAYLOAD_FILE_SIZE_OFFSET),
                buffer.getLong(MAX_PAYLOAD_FILE_SIZE_OFFSET),
                (flags & EXPAND_HEADER_FILE_FLAG) != 0,
                (flags & EXPAND_PAYLOAD_FILES_FLAG) != 0,
                (flags & ROLL_HEADER_FILE_FLAG) != 0,
                (flags & ROLL_PAYLOAD_FILES_FLAG) != 0,
                (flags & SYNC_FLAG) != 0 ? SyncMode.ON : SyncMode.OFF,
                (flags & CHECKSUMS_FLAG) != 0 ? ChecksumMode.ON : ChecksumMode.OFF);
    }

    private static IllegalStateException invalidLength(final File file, final long length) {
        return new IllegalStateException("Invalid queue meta file of length " + length + ", expected " + LENGTH +
                ": " + file);
    }

    private static void write(final FileChannel channel, final QueueLayoutConfig layout) throws IOException {
        final ByteBuffer buffer = ByteBuffer.allocate(LENGTH).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(VERSION_OFFSET, VERSION);
        buffer.putInt(HEADER_REGION_SIZE_OFFSET, layout.headerRegionSize());
        buffer.putInt(PAYLOAD_REGION_SIZE_OFFSET, layout.payloadRegionSize());
        buffer.putInt(PAYLOAD_OVERLAP_SIZE_OFFSET, layout.payloadOverlapSize());
        buffer.putInt(FLAGS_OFFSET, flags(layout));
        buffer.putLong(MIN_HEADER_FILE_SIZE_OFFSET, layout.minHeaderFileSize());
        buffer.putLong(MAX_HEADER_FILE_SIZE_OFFSET, layout.maxHeaderFileSize());
        buffer.putLong(MIN_PAYLOAD_FILE_SIZE_OFFSET, layout.minPayloadFileSize());
        buffer.putLong(MAX_PAYLOAD_FILE_SIZE_OFFSET, layout.maxPayloadFileSize());
        //magic last, and only once everything else is durable
        writeFully(channel, buffer.position(Long.BYTES));
        channel.force(true);
        writeFully(channel, buffer.putLong(0, MAGIC).position(0).limit(Long.BYTES));
        channel.force(true);
    }

    /**
     * Rewrites the flags of the given layout to the given channel of an existing meta file, while the caller holds
     * the open lock exclusively, and forces them to disk: the flags are a 4-byte aligned value written in one piece,
     * and all other values of the layout are unchanged.
     *
     * @param channel the channel of the meta file
     * @param layout  the layout with the flags to write
     * @throws IOException if writing fails
     */
    static void rewriteFlags(final FileChannel channel, final QueueLayoutConfig layout) throws IOException {
        rewriteFlags(channel, layout, false);
    }

    /**
     * Rewrites the flags of the given layout like {@link #rewriteFlags(FileChannel, QueueLayoutConfig)}, with or
     * without the repairing flag.
     *
     * @param channel   the channel of the meta file
     * @param layout    the layout with the flags to write
     * @param repairing true to set the repairing flag
     * @throws IOException if writing fails
     */
    static void rewriteFlags(final FileChannel channel, final QueueLayoutConfig layout, final boolean repairing)
            throws IOException {
        final ByteBuffer buffer = ByteBuffer.allocate(Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(0, flags(layout) | (repairing ? REPAIRING_FLAG : 0));
        while (buffer.hasRemaining()) {
            channel.write(buffer, FLAGS_OFFSET + buffer.position());
        }
        channel.force(true);
    }

    /**
     * Returns whether the compacting flag is set in the given channel of an existing meta file, while the caller
     * holds the open lock.
     *
     * @param channel the channel of the meta file
     * @return true if the queue is being compacted
     * @throws IOException if reading fails
     */
    static boolean compacting(final FileChannel channel) throws IOException {
        return (readFlags(channel) & COMPACTING_FLAG) != 0;
    }

    /**
     * Returns whether the repairing flag is set in the given channel of an existing meta file, while the caller holds
     * the open lock.
     *
     * @param channel the channel of the meta file
     * @return true if the queue is being repaired
     * @throws IOException if reading fails
     */
    static boolean repairing(final FileChannel channel) throws IOException {
        return (readFlags(channel) & REPAIRING_FLAG) != 0;
    }

    private static int readFlags(final FileChannel channel) throws IOException {
        final ByteBuffer buffer = ByteBuffer.allocate(Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        int read;
        do {
            read = channel.read(buffer, FLAGS_OFFSET + buffer.position());
        } while (read >= 0 && buffer.hasRemaining());
        return buffer.getInt(0);
    }

    /**
     * Rewrites the given layout to the given channel of an existing meta file, while the caller holds the open lock
     * exclusively, with or without the compacting flag, and forces it to disk: the flags and layout values are written
     * in one piece, the magic number and format version are unchanged.
     *
     * @param channel    the channel of the meta file
     * @param layout     the layout to write
     * @param compacting true to set the compacting flag
     * @throws IOException if writing fails
     */
    @SuppressWarnings("SameParameterValue")
    static void rewrite(final FileChannel channel, final QueueLayoutConfig layout, final boolean compacting)
            throws IOException {
        final ByteBuffer buffer = ByteBuffer.allocate(LENGTH).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(FLAGS_OFFSET, flags(layout) | (compacting ? COMPACTING_FLAG : 0));
        buffer.putInt(HEADER_REGION_SIZE_OFFSET, layout.headerRegionSize());
        buffer.putInt(PAYLOAD_REGION_SIZE_OFFSET, layout.payloadRegionSize());
        buffer.putInt(PAYLOAD_OVERLAP_SIZE_OFFSET, layout.payloadOverlapSize());
        buffer.putLong(MIN_HEADER_FILE_SIZE_OFFSET, layout.minHeaderFileSize());
        buffer.putLong(MAX_HEADER_FILE_SIZE_OFFSET, layout.maxHeaderFileSize());
        buffer.putLong(MIN_PAYLOAD_FILE_SIZE_OFFSET, layout.minPayloadFileSize());
        buffer.putLong(MAX_PAYLOAD_FILE_SIZE_OFFSET, layout.maxPayloadFileSize());
        writeFully(channel, buffer.position(FLAGS_OFFSET));
        channel.force(true);
    }

    private static void writeFully(final FileChannel channel, final ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            channel.write(buffer, buffer.position());
        }
    }

    private static int flags(final QueueLayoutConfig layout) {
        return (layout.expandHeaderFile() ? EXPAND_HEADER_FILE_FLAG : 0)
                | (layout.expandPayloadFiles() ? EXPAND_PAYLOAD_FILES_FLAG : 0)
                | (layout.rollHeaderFile() ? ROLL_HEADER_FILE_FLAG : 0)
                | (layout.rollPayloadFiles() ? ROLL_PAYLOAD_FILES_FLAG : 0)
                | (layout.syncMode() == SyncMode.ON ? SYNC_FLAG : 0)
                | (layout.checksumMode() == ChecksumMode.ON ? CHECKSUMS_FLAG : 0);
    }
}
