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

import org.tools4j.mmap.core.base.Closeable;
import org.tools4j.mmap.core.base.ErrorListener;
import org.tools4j.mmap.core.base.LifecycleListener;
import org.tools4j.mmap.core.buffer.MemoryBuffer;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;
import org.tools4j.mmap.core.internal.BootIds;
import org.tools4j.mmap.core.internal.FileChannels;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.FixedMapping;
import org.tools4j.mmap.mapping.api.FixedMutableMapping;
import org.tools4j.mmap.mapping.api.Mappings;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.queue.api.Index;
import org.tools4j.mmap.queue.config.SyncMode;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.UUID;

import static java.util.Objects.requireNonNull;

/**
 * The sync file of a queue whose {@linkplain org.tools4j.mmap.queue.config.QueueLayoutConfig#syncMode() sync mode} is
 * {@link SyncMode#ON ON}, holding the durable index, the record of the last sync, and the state that crash recovery
 * relies on. The file is binary, little-endian, and has 128 bytes; its format is covered by the format version of the
 * {@link QueueMetaFile meta file}:
 * <pre>
 *     offset  size  field
 *          0     8  persisted durable index + 1, zero if nothing is durable; written before the file is synced
 *          8     8  sync counter, incremented by every sync
 *         16     8  term, the current period of writing, incremented when the first writer opens; zero when created
 *         24     8  closed term, the last term that ended cleanly, when the last writer closed with all entries
 *                   durable; zero when created
 *         32     8  file ID of the sync file, see {@link FileChannels#fileId(FileChannel)}, written when the file is
 *                   created and with every new term, so that it differs in a copy of the file
 *         40     4  flags: bit 0 failed, set when a sync fails, cleared only by a repair; other bits zero
 *         44     4  reserved, zero
 *         48    16  boot ID of the host whose first writer started the term, see {@link BootIds}, most significant
 *                   bits first, written with every new term; zero if unknown or no term was started
 *         64     8  visible durable index + 1, zero if nothing is durable; written after the file is synced
 *         72    56  reserved, zero
 * </pre>
 * The visible durable index is on its own cache line, as readers poll it while the syncer writes the other values.
 * <p>
 * The queue is {@linkplain #clean(long) clean} if the closed term equals the term and the file ID is that of the
 * sync file: no writer has opened since the last clean close, and the queue is not a copy.
 * <p>
 * The file is {@linkplain #create(File) created} with the queue, zero-filled but for its file ID, so that a new queue
 * is clean, under the open lock, before the meta file is complete. An instance is the file {@linkplain #open(File, AccessMode, LifecycleListener, ErrorListener) opened} through a fixed mapping it owns,
 * read-only or for writing; its methods are thread-safe, as the values are read with acquire semantics and raised with
 * compare-and-set.
 */
final class QueueSyncFile implements Closeable {
    static final int LENGTH = 128;
    private static final int PERSISTED_INDEX_OFFSET = 0;
    private static final int SYNC_COUNTER_OFFSET = 8;
    private static final int TERM_OFFSET = 16;
    private static final int CLOSED_TERM_OFFSET = 24;
    private static final int FILE_ID_OFFSET = 32;
    private static final int FLAGS_OFFSET = 40;
    private static final int BOOT_ID_OFFSET = 48;
    private static final int VISIBLE_INDEX_OFFSET = 64;
    private static final int FAILED_FLAG = 1;

    private final File file;
    private final FixedMapping mapping;
    private final MemoryBuffer buffer;
    /** The mapping for writing, the same as {@link #mapping}; null if opened read-only */
    private final FixedMutableMapping mutableMapping;

    private QueueSyncFile(final File file, final FixedMapping mapping, final FixedMutableMapping mutableMapping) {
        this.file = requireNonNull(file);
        this.mapping = requireNonNull(mapping);
        this.buffer = mapping.buffer();
        this.mutableMapping = mutableMapping;
    }

    /**
     * Creates the sync file zero-filled but for its file ID, replacing the file of an incomplete queue creation, and
     * syncs it. Allocates a buffer for the file ID, once per queue creation.
     *
     * @param file the sync file
     * @throws IOException if creating, identifying or syncing the file fails
     */
    static void create(final File file) throws IOException {
        try (final RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
            final FileChannel channel = raf.getChannel();
            raf.setLength(0);
            raf.setLength(LENGTH);
            final ByteBuffer fileId = ByteBuffer.allocate(Long.BYTES).order(ByteOrder.LITTLE_ENDIAN)
                    .putLong(0, FileChannels.fileId(channel));
            while (fileId.hasRemaining()) {
                channel.write(fileId, FILE_ID_OFFSET + fileId.position());
            }
            channel.force(true);
        }
    }

    /**
     * Validates the length of the sync file of an existing queue.
     *
     * @param file the sync file
     * @throws IllegalStateException if the file does not exist or does not have the sync file length
     */
    static void validate(final File file) {
        final long length = file.length();
        if (length != LENGTH) {
            throw new IllegalStateException("Invalid queue sync file of length " + length + ", expected " + LENGTH +
                    ": " + file);
        }
    }

    /**
     * Opens the sync file of an existing queue.
     *
     * @param file              the sync file
     * @param accessMode        read-only, or read-write to raise the durable index and set the failed flag
     * @param lifecycleListener the lifecycle listener of the mapping
     * @param errorListener     the error listener of the mapping
     * @return the opened sync file, to be closed by the caller
     * @throws IllegalStateException if the file does not exist or does not have the sync file length
     */
    static QueueSyncFile open(final File file,
                              final AccessMode accessMode,
                              final LifecycleListener lifecycleListener,
                              final ErrorListener errorListener) {
        validate(file);
        if (accessMode == AccessMode.READ_ONLY) {
            return new QueueSyncFile(file, Mappings.fixedMapping(file, OpenMode.READ_ONLY, 0, LENGTH,
                    lifecycleListener, errorListener), null);
        }
        final FixedMutableMapping mutable = Mappings.fixedMutableMapping(file, OpenMode.READ_WRITE, 0, LENGTH,
                lifecycleListener, errorListener);
        return new QueueSyncFile(file, mutable, mutable);
    }

    /**
     * Returns the persisted durable index, up to which entries are on disk.
     *
     * @return the persisted durable index, {@link Index#NULL} if no entry is durable
     */
    long persistedIndex() {
        return buffer.getLongAcquire(PERSISTED_INDEX_OFFSET) - 1;
    }

    /**
     * Returns the visible durable index, the persisted durable index once the sync file itself is on disk.
     *
     * @return the visible durable index, {@link Index#NULL} if no entry is durable
     */
    long visibleIndex() {
        return buffer.getLongAcquire(VISIBLE_INDEX_OFFSET) - 1;
    }

    /**
     * Returns whether a sync failed, in any process, since the queue was created or last repaired.
     *
     * @return true if a sync failed
     */
    boolean failed() {
        return (buffer.getIntAcquire(FLAGS_OFFSET) & FAILED_FLAG) != 0;
    }

    /**
     * Returns the term, the current period of writing, from the first writer opening to the last one closing.
     *
     * @return the term, zero if no writer has opened yet
     */
    long term() {
        return buffer.getLongAcquire(TERM_OFFSET);
    }

    /**
     * Returns the closed term, the last term that ended cleanly, with all entries durable.
     *
     * @return the closed term, zero if no term has ended cleanly yet
     */
    long closedTerm() {
        return buffer.getLongAcquire(CLOSED_TERM_OFFSET);
    }

    /**
     * Returns the file ID stored in the sync file, which differs from the ID of the file itself in a copy.
     *
     * @return the stored file ID
     */
    long fileId() {
        return buffer.getLongAcquire(FILE_ID_OFFSET);
    }

    /**
     * Returns whether the queue is clean: the closed term equals the term, so that no writer has opened since the last
     * clean close, and the stored file ID is that of the sync file, so that the queue is not a copy. To be invoked
     * while holding the open lock, so that no writer opens or closes meanwhile.
     *
     * @param fileId the ID of the sync file, see {@link FileChannels#fileId(FileChannel)}
     * @return true if the queue is clean
     */
    boolean clean(final long fileId) {
        return closedTerm() == term() && fileId() == fileId;
    }

    /**
     * Returns the boot ID of the host whose first writer started the term. Allocates the ID, once per call, invoked
     * when a writer or reader opens.
     *
     * @return the boot ID, null if unknown
     */
    UUID bootId() {
        final long mostSignificantBits = buffer.getLongAcquire(BOOT_ID_OFFSET);
        final long leastSignificantBits = buffer.getLongAcquire(BOOT_ID_OFFSET + Long.BYTES);
        return mostSignificantBits == 0 && leastSignificantBits == 0 ? null :
                new UUID(mostSignificantBits, leastSignificantBits);
    }

    /**
     * Starts a new term: stores the file ID and the boot ID of this host, then the incremented term with release
     * semantics, so that a reader seeing the new term also sees both IDs; to be invoked by the first writer to open,
     * holding the open lock exclusively, after any recovery, and followed by {@linkplain #sync() syncing} the sync file
     * before any entry is appended.
     *
     * @param fileId the ID of the sync file, see {@link FileChannels#fileId(FileChannel)}
     * @return the new term
     * @throws IllegalStateException if the file was opened read-only
     */
    long startTerm(final long fileId) {
        final MutableMemoryBuffer writable = writableBuffer();
        final long term = writable.getLong(TERM_OFFSET) + 1;
        final UUID bootId = BootIds.current();
        writable.putLong(FILE_ID_OFFSET, fileId);
        writable.putLong(BOOT_ID_OFFSET, bootId == null ? 0 : bootId.getMostSignificantBits());
        writable.putLong(BOOT_ID_OFFSET + Long.BYTES, bootId == null ? 0 : bootId.getLeastSignificantBits());
        writable.putLongRelease(TERM_OFFSET, term);
        return term;
    }

    /**
     * Ends the given term cleanly by storing it as the closed term; to be invoked by the last writer to close, holding
     * the open lock exclusively, once all entries are durable, and followed by {@linkplain #sync() syncing} the sync
     * file.
     *
     * @param term the term to end, the current one
     * @throws IllegalStateException if the file was opened read-only
     */
    void closeTerm(final long term) {
        writableBuffer().putLongRelease(CLOSED_TERM_OFFSET, term);
    }

    /**
     * Raises the persisted durable index to the given index unless it is higher already, and counts the sync; to be
     * invoked once the entries up to the index are on disk, and followed by {@linkplain #sync() syncing} the sync file.
     *
     * @param index the index up to which entries are on disk
     * @throws IllegalStateException if the file was opened read-only
     */
    void persist(final long index) {
        final MutableMemoryBuffer writable = writableBuffer();
        raise(writable, PERSISTED_INDEX_OFFSET, index + 1);
        writable.getAndAddLong(SYNC_COUNTER_OFFSET, 1);
    }

    /**
     * Raises the visible durable index to the given index unless it is higher already; to be invoked once the sync file
     * with the persisted index is on disk.
     *
     * @param index the persisted durable index
     * @throws IllegalStateException if the file was opened read-only
     */
    void publish(final long index) {
        raise(writableBuffer(), VISIBLE_INDEX_OFFSET, index + 1);
    }

    private static void raise(final MutableMemoryBuffer writable, final int offset, final long value) {
        //NOTE: opaque suffices, the CAS checks the value read
        long current = writable.getLongOpaque(offset);
        while (current < value) {
            final long witness = writable.compareAndExchangeLong(offset, current, value);
            if (witness == current) {
                return;
            }
            current = witness;
        }
    }

    /**
     * Lowers the persisted and visible durable index to the given index unless they are lower already, when
     * recovering a copy of the queue, whose entries are not known to be on disk; to be invoked by the first writer to
     * open, holding the open lock exclusively, and followed by {@linkplain #sync() syncing} the sync file.
     *
     * @param index the index to lower the durable index to, {@link Index#NULL} for a copy
     * @throws IllegalStateException if the file was opened read-only
     */
    void lowerDurableIndex(final long index) {
        final MutableMemoryBuffer writable = writableBuffer();
        lower(writable, PERSISTED_INDEX_OFFSET, index + 1);
        lower(writable, VISIBLE_INDEX_OFFSET, index + 1);
    }

    private static void lower(final MutableMemoryBuffer writable, final int offset, final long value) {
        if (writable.getLong(offset) > value) {
            writable.putLongRelease(offset, value);
        }
    }

    /**
     * Returns the ID of the sync file itself, to compare with the {@linkplain #fileId() stored one}; opens a channel
     * on the file, which holds no lock, and allocates, once per check when a writer opens or a reader checks the queue.
     *
     * @return the ID of the sync file, see {@link FileChannels#fileId(FileChannel)}
     * @throws UncheckedIOException if the file cannot be opened or identified
     */
    long idOfFile() {
        try (final FileChannel channel = FileChannel.open(file.toPath())) {
            return FileChannels.fileId(channel);
        } catch (final IOException e) {
            throw new UncheckedIOException("Identifying queue sync file " + file + " failed: " + e, e);
        }
    }

    /**
     * Sets the failed flag, which stops every syncer of the queue from raising the durable index.
     *
     * @throws IllegalStateException if the file was opened read-only
     */
    void markFailed() {
        writableBuffer().getAndBitwiseOrInt(FLAGS_OFFSET, FAILED_FLAG);
    }

    /**
     * Clears the failed flag, when repairing the queue with exclusive access, once the entries kept are on disk; to be
     * followed by {@linkplain #sync() syncing} the sync file.
     *
     * @throws IllegalStateException if the file was opened read-only
     */
    void clearFailed() {
        writableBuffer().getAndBitwiseAndInt(FLAGS_OFFSET, ~FAILED_FLAG);
    }

    /**
     * Syncs the sync file to disk.
     *
     * @throws java.io.UncheckedIOException if syncing fails
     * @throws IllegalStateException        if the file was opened read-only
     */
    void sync() {
        writableMapping().sync();
    }

    private MutableMemoryBuffer writableBuffer() {
        return writableMapping().buffer();
    }

    private FixedMutableMapping writableMapping() {
        if (mutableMapping == null) {
            throw new IllegalStateException("Queue sync file is opened read-only: " + file);
        }
        return mutableMapping;
    }

    @Override
    public boolean isClosed() {
        return mapping.isClosed();
    }

    @Override
    public void close() {
        mapping.close();
    }

    @Override
    public String toString() {
        return "QueueSyncFile:file=" + file + "|closed=" + isClosed();
    }
}
