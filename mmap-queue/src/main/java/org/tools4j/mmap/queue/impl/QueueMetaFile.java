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

import org.tools4j.mmap.core.internal.FileStores;
import org.tools4j.mmap.core.base.Closeable;
import org.tools4j.mmap.core.base.Describable;
import org.tools4j.mmap.core.base.ErrorListener;
import org.tools4j.mmap.core.base.LifecycleListener;
import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;
import org.tools4j.mmap.core.concurrent.AtomicIdBitSet;
import org.tools4j.mmap.core.internal.Closeables;
import org.tools4j.mmap.core.internal.FileChannels;
import org.tools4j.mmap.mapping.api.FixedMutableMapping;
import org.tools4j.mmap.mapping.api.Mappings;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.mapping.api.ReadWriteOpenMode;
import org.tools4j.mmap.queue.config.QueueLayoutConfig;
import org.tools4j.mmap.queue.config.SyncMode;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.Arrays;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.core.internal.Validations.validateNotClosed;
import static org.tools4j.mmap.queue.impl.QueueMetaFormat.LENGTH;

/**
 * The queue meta file, which stores the {@link QueueLayoutConfig queue layout} and the appender IDs in use, in the
 * format of {@link QueueMetaFormat}.
 * <p>
 * The file is written through mappings only, never with {@code write(2)}, as {@code hugetlbfs} has none, and needs no
 * lock file of its own, as it is created at its full length and never grows. The layout is written while the
 * {@linkplain QueueOpenLock open lock} of the queue is held exclusively, and read while it is held shared, through
 * the static methods. The magic number is written last, so that a meta file without magic number is incomplete, for
 * instance because its creator crashed, and is treated as if the queue did not exist, unless it is longer than a meta
 * file, which makes it a foreign file. The compacting and repairing {@linkplain QueueMetaFlag flags} are set while a
 * compaction replaces the queue files, and while a repair moves entries, so that the queue cannot be opened until the
 * change is complete; they are mutually exclusive: writing one clears the other.
 * <p>
 * An instance is the meta file opened for writing, mapped for its lifetime: queue instances open for writing acquire
 * and release appender IDs through it, atomically, concurrently with other threads and processes, and the queue admin
 * rewrites the layout and flags. Instances with different max appender IDs share the IDs, each acquiring only IDs
 * below its own max, lowest available ID first.
 */
final class QueueMetaFile implements Closeable, Describable {
    private final File file;
    private final FixedMutableMapping mapping;
    private final QueueMetaFormat format;
    private final AtomicIdBitSet appenderIds;
    private final LifecycleListener lifecycleListener;
    private int acquiredWhenClosed;//only used for the description after close

    private QueueMetaFile(final File file,
                          final FixedMutableMapping mapping,
                          final int maxAppenderIds,
                          final boolean changing,
                          final LifecycleListener lifecycleListener) {
        this.file = requireNonNull(file);
        this.mapping = requireNonNull(mapping);
        this.format = new QueueMetaFormat(mapping.buffer());
        if (!validate(file, LENGTH, format, changing)) {
            throw queueDoesNotExist(file);
        }
        this.appenderIds = new AtomicIdBitSet(format.appenderIds(), maxAppenderIds);
        this.lifecycleListener = requireNonNull(lifecycleListener);
        lifecycleListener.onOpened(this);
    }

    /**
     * Opens the complete meta file of an existing queue, mapping it for reading and writing.
     *
     * @param file              the meta file
     * @param maxAppenderIds    the max appender IDs of this instance, only IDs below this value are acquired
     * @param changing          true to open the file also if the queue is being compacted or repaired
     * @param lifecycleListener the listener notified when the mapping and the meta file are opened and closed
     * @param errorListener     the listener notified about errors of the mapping that cannot be thrown
     * @return the meta file, to be closed by the caller
     * @throws IllegalArgumentException if the max appender IDs are not in {@code [1, 256]}, or the queue does not
     *                                  exist, its meta file missing or incomplete
     * @throws IllegalStateException if the file is not a queue meta file of the supported format version, or the queue
     *                               is being compacted or repaired and changing is false
     */
    static QueueMetaFile open(final File file,
                              final int maxAppenderIds,
                              final boolean changing,
                              final LifecycleListener lifecycleListener,
                              final ErrorListener errorListener) {
        QueueValidations.validateMaxAppenders(maxAppenderIds);
        final int length = lengthIn(file.getAbsoluteFile().getParentFile());
        if (file.length() < length) {
            throw invalidOrMissing(file, changing);
        }
        final FixedMutableMapping mapping = Mappings.fixedMutableMapping(file, OpenMode.READ_WRITE, 0, length,
                lifecycleListener, errorListener);
        try {
            return new QueueMetaFile(file, mapping, maxAppenderIds, changing, lifecycleListener);
        } catch (final Throwable t) {
            Closeables.closeOnFailure(mapping, t);
            throw t;
        }
    }

    /**
     * Acquires the lowest free appender ID below the max of this instance.
     *
     * @return the acquired ID
     * @throws IllegalStateException if no IDs are left or if this meta file is closed
     */
    int acquireAppenderId() {
        final int id = tryAcquireAppenderId();
        if (id == AtomicIdBitSet.NO_ID) {
            throw new IllegalStateException("Exceeded max number of " + appenderIds.maxIds() + " appender IDs " +
                    "of queue meta file: " + file);
        }
        return id;
    }

    /**
     * Acquires the lowest free appender ID below the max of this instance, if there is one.
     *
     * @return the acquired ID, or {@link AtomicIdBitSet#NO_ID} if all IDs below the max are acquired
     * @throws IllegalStateException if this meta file is closed
     */
    int tryAcquireAppenderId() {
        validateNotClosed(this);
        return appenderIds.acquire();
    }

    /**
     * Releases the given appender ID.
     *
     * @param id the ID to release
     * @return true if the ID was released, and false if it was not acquired
     * @throws IllegalArgumentException if the ID is not below the max of this instance
     * @throws IllegalStateException if this meta file is closed
     */
    boolean releaseAppenderId(final int id) {
        validateNotClosed(this);
        return appenderIds.release(id);
    }

    /**
     * Releases all acquired appender IDs below the max of this instance, when no appender holding them is running any
     * more, for instance as their writers ended without closing. Allocates the returned array.
     *
     * @return the released IDs in ascending order
     * @throws IllegalStateException if this meta file is closed
     */
    int[] releaseAllAppenderIds() {
        validateNotClosed(this);
        final int[] released = new int[appenderIds.maxIds()];
        int count = 0;
        for (int id = 0; id < released.length; id++) {
            if (appenderIds.release(id)) {
                released[count++] = id;
            }
        }
        return Arrays.copyOf(released, count);
    }

    /**
     * Returns the number of appender IDs currently acquired, including IDs above the max of this instance.
     *
     * @return the IDs currently acquired, or zero if this meta file is closed
     */
    int acquiredAppenderIdCount() {
        return isClosed() ? 0 : appenderIds.acquired();
    }

    /**
     * Returns the stored layout.
     *
     * @return the layout
     * @throws IllegalStateException if this meta file is closed
     */
    QueueLayoutConfig layout() {
        validateNotClosed(this);
        return format.layout();
    }

    /**
     * Returns whether the given flag is set, for instance that of a change in progress.
     *
     * @param flag the flag
     * @return true if set
     * @throws IllegalStateException if this meta file is closed
     */
    boolean isSet(final QueueMetaFlag flag) {
        validateNotClosed(this);
        return format.isSet(flag);
    }

    /**
     * Writes the given layout without the flag of a change in progress, while the caller holds the open lock
     * exclusively, and syncs it to disk; the magic number, the format version and the appender IDs are unchanged.
     *
     * @param layout the layout to write, with sync and checksum modes resolved
     * @throws IllegalStateException if this meta file is closed
     */
    void writeLayout(final QueueLayoutConfig layout) {
        write(layout, 0);
    }

    /**
     * Writes the given layout like {@link #writeLayout(QueueLayoutConfig)}, with the given flag of a change in
     * progress set.
     *
     * @param layout     the layout to write, with sync and checksum modes resolved
     * @param changeFlag {@link QueueMetaFlag#COMPACTING} or {@link QueueMetaFlag#REPAIRING}
     * @throws IllegalStateException if this meta file is closed
     */
    void writeLayout(final QueueLayoutConfig layout, final QueueMetaFlag changeFlag) {
        assert changeFlag == QueueMetaFlag.COMPACTING || changeFlag == QueueMetaFlag.REPAIRING;
        write(layout, changeFlag.mask());
    }

    private void write(final QueueLayoutConfig layout, final int changeFlags) {
        validateNotClosed(this);
        format.putLayout(layout, changeFlags);
        mapping.sync();
    }

    @Override
    public boolean isClosed() {
        return mapping.isClosed();
    }

    @Override
    public void close() {
        if (!isClosed()) {
            acquiredWhenClosed = appenderIds.acquired();
            mapping.close();
            lifecycleListener.onClosed(this);
        }
    }

    @Override
    public StringBuilder describeTo(final StringBuilder sb) {
        return sb.append("QueueMetaFile")
                .append(":file=").append(file)
                .append("|maxAppenderIds=").append(appenderIds.maxIds())
                .append("|acquiredAppenderIds=").append(isClosed() ? acquiredWhenClosed : appenderIds.acquired())
                .append("|closed=").append(isClosed());
    }

    @Override
    public String toString() {
        return Describable.describe(this);
    }

    /**
     * Reads the queue layout from the meta file of the given queue files, if it exists and is complete.
     *
     * @param files the queue files
     * @return the queue layout, or null if the meta file does not exist or is incomplete
     * @throws IllegalStateException if the file is not a queue meta file, has an unsupported format version, or the
     *                               queue is being compacted or repaired
     */
    static QueueLayoutConfig readLayout(final QueueFiles files) {
        return readLayout(files, false);
    }

    /**
     * Reads the queue layout from the meta file of the given queue files, if it exists and is complete, optionally
     * also while the queue is being compacted or repaired.
     *
     * @param files    the queue files
     * @param changing true to read the layout also if the queue is being compacted or repaired
     * @return the queue layout, or null if the meta file does not exist or is incomplete
     * @throws IllegalStateException if the file is not a queue meta file, has an unsupported format version, or the
     *                               queue is being compacted or repaired and changing is false
     */
    static QueueLayoutConfig readLayout(final QueueFiles files, final boolean changing) {
        return readLayout(files.metaFile(), files.openLockFile(), changing);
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
    static QueueLayoutConfig readLayout(final File file, final File openLockFile, final boolean changing) {
        if (!file.isFile()) {
            return null;
        }
        try (final QueueOpenLock ignored = QueueOpenLock.lockShared(openLockFile);
             final RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            final QueueMetaFormat format = read(file, raf.getChannel(), changing);
            return format == null ? null : format.layout();
        } catch (final IOException e) {
            throw new IllegalStateException("Reading queue meta file " + file + " failed: " + e, e);
        }
    }

    /**
     * Reads the bytes of the meta file from the given channel, while the caller holds the open lock, and validates
     * them. Reads them into direct memory aligned to 8 bytes, allocated once per call, without a further copy, so that
     * the appender IDs can be read with ordered access.
     *
     * @param file     the meta file, used in exceptions
     * @param channel  the channel of the meta file
     * @param changing true to accept a queue being compacted or repaired
     * @return the format over the bytes read, or null if the file is incomplete
     * @throws IOException if reading fails
     * @throws IllegalStateException if the file is not a queue meta file, has an unsupported format version, or the
     *                               queue is being compacted or repaired and changing is false
     */
    static QueueMetaFormat read(final File file, final FileChannel channel, final boolean changing)
            throws IOException {
        final long length = channel.size();
        //NOTES: - we need aligned memory for ordered access of appender IDs
        //       - bytes after LENGTH are ignored
        //       - if not enough bytes are read they stay zero in the buffer
        final MutableMemoryBuffer buffer = MemoryBuffers.allocateDirect(LENGTH);
        final ByteBuffer bytes = buffer.byteBuffer();
        final int offset = buffer.wrapOffset();
        bytes.position(offset).limit(offset + LENGTH);
        int read;
        do {
            read = channel.read(bytes, bytes.position() - offset);
        } while (read >= 0 && bytes.hasRemaining());
        final QueueMetaFormat format = new QueueMetaFormat(buffer);
        return validate(file, length, format, changing) ? format : null;
    }

    /**
     * Validates the meta file of the given length and content, returning false if it is incomplete, its magic number
     * not written yet.
     */
    private static boolean validate(final File file,
                                    final long length,
                                    final QueueMetaFormat format,
                                    final boolean changing) {
        final long magic = format.magic();
        if (magic == QueueMetaFormat.NO_MAGIC &&
                (length <= LENGTH || length <= FileStores.hugePageSize(file.getAbsoluteFile().getParentFile()))) {
            return false;
        }
        if (magic != QueueMetaFormat.MAGIC) {
            throw new IllegalStateException("Not a queue meta file: " + file);
        }
        if (length < QueueMetaFormat.VERSION_OFFSET + Integer.BYTES) {
            throw invalidLength(file, length);
        }
        final int version = format.version();
        if (version != QueueMetaFormat.VERSION) {
            throw new IllegalStateException("Unsupported queue format version " + version + ", expected " +
                    QueueMetaFormat.VERSION + ": " + file);
        }
        if (length < LENGTH) {
            throw invalidLength(file, length);
        }
        if (!format.isChecksumValid()) {
            throw new IllegalStateException("Corrupt queue meta file, its checksum does not match: " + file);
        }
        final int unknownFlags = format.flags() & ~QueueMetaFlag.KNOWN_MASK;
        if (unknownFlags != 0) {
            throw new IllegalStateException("Unknown flags 0x" + Integer.toHexString(unknownFlags) +
                    " in queue meta file: " + file);
        }
        if (!changing && format.isSet(QueueMetaFlag.COMPACTING)) {
            throw new IllegalStateException("Queue '" + file.getAbsoluteFile().getParent() + "' is being compacted, " +
                    "or its compaction was interrupted: complete it with QueueAdmin.compact() or mmap-admin compact");
        }
        if (!changing && format.isSet(QueueMetaFlag.REPAIRING)) {
            throw new IllegalStateException("Queue '" + file.getAbsoluteFile().getParent() + "' is being repaired, " +
                    "or its repair was interrupted: complete it with QueueAdmin.repair(..) or mmap-admin repair");
        }
        return true;
    }

    /**
     * Returns the exception for a meta file shorter than the meta file length: an invalid file, or a missing or
     * incomplete one, as determined by reading it.
     */
    private static RuntimeException invalidOrMissing(final File file, final boolean changing) {
        if (!file.isFile()) {
            return queueDoesNotExist(file);
        }
        try (final RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            final long length = raf.length();
            return read(file, raf.getChannel(), changing) == null ? queueDoesNotExist(file) :
                    invalidLength(file, length);
        } catch (final IOException e) {
            return new IllegalStateException("Reading queue meta file " + file + " failed: " + e, e);
        } catch (final IllegalStateException e) {
            return e;
        }
    }

    /**
     * Returns the length of the meta file of a queue in the given directory: one huge page on hugetlbfs, as its
     * files and mappings are huge page multiples in length, else {@link QueueMetaFormat#LENGTH}
     */
    private static int lengthIn(final File directory) {
        return Math.toIntExact(Math.max(LENGTH, FileStores.hugePageSize(directory)));
    }

    private static IllegalArgumentException queueDoesNotExist(final File file) {
        return new IllegalArgumentException("Queue does not exist: " + file.getAbsoluteFile().getParent());
    }

    private static IllegalStateException invalidLength(final File file, final long length) {
        return new IllegalStateException("Invalid queue meta file of length " + length + ", expected at least " +
                LENGTH + ": " + file);
    }

    /**
     * Opens the meta file for writing as defined by the open mode, creating it if the queue is created, and returns
     * the existing or newly written queue layout; to be invoked while holding the {@linkplain QueueOpenLock open lock}
     * exclusively. A created meta file is durable, and so are the names of the queue files and of the queue directory,
     * as both directories are synced, whatever the sync mode of the queue.
     *
     * @param files           the queue files, all but the meta and lock files deleted under the open lock if the
     *                        queue is recreated
     * @param openMode        the open mode
     * @param layoutToCreate  the queue layout to write if the queue is created
     * @return the existing queue layout, or a snapshot of the given one if the queue was created
     * @throws IllegalArgumentException if the queue cannot be opened as defined by the open mode
     * @throws IllegalStateException if the file is not a queue meta file, or has an unsupported format version
     */
    static QueueLayoutConfig openLayout(final QueueFiles files,
                                        final ReadWriteOpenMode openMode,
                                        final QueueLayoutConfig layoutToCreate) {
        final File file = files.metaFile();
        if (openMode == OpenMode.READ_WRITE && !file.isFile()) {
            throw queueDoesNotExist(file);
        }
        try (final RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
            return openLayout(files, raf, openMode, layoutToCreate);
        } catch (final IOException e) {
            throw new IllegalStateException("Opening queue meta file " + file + " failed: " + e, e);
        }
    }

    private static QueueLayoutConfig openLayout(final QueueFiles files,
                                                final RandomAccessFile raf,
                                                final ReadWriteOpenMode openMode,
                                                final QueueLayoutConfig layoutToCreate) throws IOException {
        final File file = files.metaFile();
        final QueueMetaFormat existing = read(file, raf.getChannel(), false);
        switch (openMode) {
            case READ_WRITE -> {
                if (existing == null) {
                    throw queueDoesNotExist(file);
                }
                return existing.layout();
            }
            case CREATE -> {
                if (existing != null) {
                    throw new IllegalArgumentException("Queue already exists: " + file.getAbsoluteFile().getParent());
                }
            }
            case OPEN_OR_CREATE -> {
                if (existing != null) {
                    return existing.layout();
                }
            }
            case RECREATE -> {
                //the queue does not exist any more before its other files are deleted
                raf.setLength(0);
                files.deleteAllButMetaFile();
            }
            default -> throw new IllegalArgumentException("Unsupported open mode: " + openMode);
        }
        final File directory = file.getAbsoluteFile().getParentFile();
        final QueueLayoutConfig layout = QueueLayoutConfigImpl.of(layoutToCreate, directory);
        files.createLockFiles();
        if (layout.syncMode() == SyncMode.ON) {
            QueueSyncFile.create(files.syncFile());
        }
        create(file, raf, layout, lengthIn(directory));
        //the names of the queue files, and of the queue directory, durable with the content of the meta file
        FileChannels.forceDirectory(directory);
        FileChannels.forceDirectory(directory.getParentFile());
        return layout;
    }

    /**
     * Creates the meta file with the given layout, replacing the content of an incomplete one, through a mapping, the
     * magic number last and only once everything else is durable; the appender IDs start with none in use.
     */
    private static void create(final File file,
                               final RandomAccessFile raf,
                               final QueueLayoutConfig layout,
                               final int length) throws IOException {
        raf.setLength(0);
        raf.setLength(length);
        try (final FixedMutableMapping mapping = Mappings.fixedMutableMapping(file, OpenMode.READ_WRITE, 0, length)) {
            final QueueMetaFormat format = new QueueMetaFormat(mapping.buffer());
            format.putLayout(layout, 0);
            mapping.sync();
            raf.getChannel().force(true);
            format.putMagic();
            mapping.sync();
        }
    }
}
