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

import org.tools4j.mmap.core.buffer.MemoryBuffer;
import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;
import org.tools4j.mmap.core.concurrent.AtomicIdBitSet;
import org.tools4j.mmap.core.internal.Closeables;
import org.tools4j.mmap.core.internal.FileChannelLock;
import org.tools4j.mmap.mapping.api.DynamicMapping;
import org.tools4j.mmap.mapping.api.DynamicMutableMapping;
import org.tools4j.mmap.mapping.api.Mappings;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.mapping.config.MappingConfig;
import org.tools4j.mmap.mapping.config.MappingStrategyConfig;
import org.tools4j.mmap.mapping.impl.RollingFiles;
import org.tools4j.mmap.queue.api.Appender;
import org.tools4j.mmap.queue.api.Entry;
import org.tools4j.mmap.queue.api.EntryHeader;
import org.tools4j.mmap.queue.api.EntryIterator;
import org.tools4j.mmap.queue.api.Index;
import org.tools4j.mmap.queue.api.IndexReader;
import org.tools4j.mmap.queue.api.IterableContext;
import org.tools4j.mmap.queue.api.Queue;
import org.tools4j.mmap.queue.api.QueueAdmin;
import org.tools4j.mmap.queue.config.ChecksumMode;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.QueueLayoutConfig;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.LongConsumer;
import java.util.function.ObjLongConsumer;
import java.util.function.Predicate;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.queue.impl.Headers.NULL_HEADER;
import static org.tools4j.mmap.queue.impl.QueueMappingConfigs.headerMappingConfig;
import static org.tools4j.mmap.queue.impl.QueueMappingConfigs.payloadMappingConfig;

/**
 * The {@link QueueAdmin}: reading operations open the queue read-only, changing operations hold the exclusive lock of
 * the queue's meta file and all appender IDs while they run, through an {@link ExclusiveAccess}.
 */
public final class QueueAdminImpl implements QueueAdmin {
    private final File directory;
    private final QueueFiles files;
    private final QueueConfig defaults = QueueConfig.getDefault();

    public QueueAdminImpl(final File directory) {
        this.directory = requireNonNull(directory);
        this.files = new QueueFiles(directory);
        layout();//fails if the queue does not exist
    }

    @Override
    public QueueLayoutConfig layout() {
        final QueueLayoutConfig layout = QueueMetaFile.read(files.metaFile());
        if (layout == null) {
            throw queueDoesNotExist();
        }
        return layout;
    }

    @Override
    public long size() {
        try (final Queue queue = openReadOnly();
             final IndexReader indexReader = queue.createIndexReader()) {
            return indexReader.size();
        }
    }

    @Override
    public long validateChecksums(final LongConsumer invalidEntries) {
        requireNonNull(invalidEntries);
        try (final Queue queue = openReadOnly();
             final EntryIterator iterator = queue.createEntryIterator();
             final IterableContext entries = iterator.readingFromFirst()) {
            if (queue.layout().checksumMode() != ChecksumMode.ON) {
                throw new IllegalStateException("Checksums are off for queue " + files.queueName());
            }
            long count = 0;
            for (final Entry entry : entries) {
                if (entry.storedChecksum() != entry.computeChecksum()) {
                    invalidEntries.accept(entry.index());
                }
                count++;
            }
            return count;
        }
    }

    private Queue openReadOnly() {
        if (!files.metaFile().isFile()) {
            throw queueDoesNotExist();
        }
        return Queue.open(directory, OpenMode.READ_ONLY);
    }

    private IllegalArgumentException queueDoesNotExist() {
        return new IllegalArgumentException("Queue does not exist: " + directory);
    }

    @Override
    public long enableChecksums() {
        try (final ExclusiveAccess access = new ExclusiveAccess()) {
            if (access.layout.checksumMode() == ChecksumMode.ON) {
                return 0;
            }
            final long entries = checksumAllEntries(access.layout);
            syncFiles(files, false);
            access.writeLayout(access.layout.withChecksumMode(ChecksumMode.ON));
            return entries;
        }
    }

    @Override
    public void disableChecksums() {
        try (final ExclusiveAccess access = new ExclusiveAccess()) {
            if (access.layout.checksumMode() != ChecksumMode.OFF) {
                access.writeLayout(access.layout.withChecksumMode(ChecksumMode.OFF));
            }
        }
    }

    @Override
    public long copyTo(final File directory) {
        return copyTo(directory, true);
    }

    @Override
    public long copyTo(final File directory, final boolean exclusive) {
        return copy(directory, exclusive, null, entry -> true, index -> {});
    }

    @Override
    public long copyTo(final File directory, final boolean exclusive, final QueueLayoutConfig layout,
                       final Predicate<? super Entry> filter, final LongConsumer removedEntries) {
        return copy(directory, exclusive, requireNonNull(layout), requireNonNull(filter),
                requireNonNull(removedEntries));
    }

    /** Copies to a new queue with the given layout, or the source layout if null */
    private long copy(final File directory, final boolean exclusive, final QueueLayoutConfig layout,
                      final Predicate<? super Entry> filter, final LongConsumer removedEntries) {
        if (new QueueFiles(directory).metaFile().exists()) {
            throw new IllegalArgumentException("Queue exists already: " + directory);
        }
        if (exclusive) {
            try (final ExclusiveAccess access = new ExclusiveAccess()) {
                return copyEntries(access.layout, directory, layout == null ? access.layout : layout, filter,
                        removedEntries);
            }
        }
        final QueueLayoutConfig source = layout();
        return copyEntries(source, directory, layout == null ? source : layout, filter, removedEntries);
    }

    /**
     * Appends the entries up to the first empty header that the filter keeps to a new queue created with the given
     * layout, validating their checksums, and syncs the new queue; deletes the new queue if this fails.
     */
    private long copyEntries(final QueueLayoutConfig source, final File directory, final QueueLayoutConfig layout,
                             final Predicate<? super Entry> filter, final LongConsumer removedEntries) {
        final boolean createdDirectory = !directory.exists();
        final QueueFiles target = new QueueFiles(directory);
        final Queue queue = Queue.open(directory, OpenMode.CREATE, QueueLayoutConfigs.applyLayout(defaults, layout));
        try {
            final boolean checksums = source.checksumMode() == ChecksumMode.ON;
            final int maxEntryLength = queue.layout().maxEntryLength();
            final EntryFlyweight entry = new EntryFlyweight();
            final long[] copied = {0};
            try (final Appender appender = queue.createAppender()) {
                forEachEntry(source, (file, config) -> Mappings.dynamicMapping(file, OpenMode.READ_ONLY, config),
                        (payload, index) -> {
                            entry.wrap(payload.buffer(), index, checksums);
                            if (!filter.test(entry)) {
                                removedEntries.accept(index);
                                return;
                            }
                            if (entry.storedChecksum() != entry.computeChecksum()) {
                                throw new IllegalStateException("Entry " + index + " of queue " + files.queueName() +
                                        " is corrupt: its checksums differ");
                            }
                            if (entry.length() > maxEntryLength) {
                                throw new IllegalStateException("Entry " + index + " of queue " + files.queueName() +
                                        " is longer than the max entry length " + maxEntryLength + " of the copy: " +
                                        entry.length());
                            }
                            appender.append(entry.buffer(), 0, entry.length());
                            copied[0]++;
                        });
            }
            queue.close();
            syncFiles(target, true);
            //TODO force the directory of the copy (FileChannels.forceDirectory of the msync work), and its parent if
            //     the copy created it, so that the new files are durable
            return copied[0];
        } catch (final Throwable t) {
            Closeables.closeOnFailure(queue, t);
            deleteOnFailure(target, createdDirectory ? directory : null, t);
            throw t;
        }
    }

    /** Deletes the files of a queue whose creation failed, and its directory if not null */
    private static void deleteOnFailure(final QueueFiles queue, final File directory, final Throwable failure) {
        final File[] queueFiles = queue.listFiles();
        for (final File file : queueFiles == null ? new File[0] : queueFiles) {
            if (!file.delete()) {
                failure.addSuppressed(new IllegalStateException("Deleting file " + file + " failed"));
            }
        }
        if (directory != null && !directory.delete()) {
            failure.addSuppressed(new IllegalStateException("Deleting directory " + directory + " failed"));
        }
    }

    @Override
    public long truncate(final long size) {
        if (size < 0) {
            throw new IllegalArgumentException("Invalid size " + size + ", must not be negative");
        }
        try (final ExclusiveAccess access = new ExclusiveAccess()) {
            if (size > Index.MAX) {
                return 0;
            }
            final QueueConfig config = QueueLayoutConfigs.applyLayout(defaults, access.layout);
            final long last;
            try (final DynamicMutableMapping header = Mappings.dynamicMutableMapping(files.headerFile(),
                    OpenMode.OPEN_OR_CREATE, headerMappingConfig(config, MappingStrategyConfig.getDefaultSync(),
                            config.appenderConfig().maxOpenHeaderFiles(), 0, false))) {
                last = Headers.binarySearchLastIndex(header, size);
                //from the last entry downwards, so that the headers stay dense if this is interrupted
                for (long index = last; index >= size; index--) {
                    if (!Headers.moveToHeaderIndex(header, index)) {
                        throw new IllegalStateException("Moving to header of entry " + index + " failed for queue " +
                                files.queueName());
                    }
                    header.buffer().putLongRelease(0, NULL_HEADER);
                }
            }
            if (last == Index.NULL) {
                return 0;
            }
            //TODO msync the cleared headers from the last one downwards (msync work), so that a machine crash cannot
            //     leave a gap in the headers by writing back some pages but not those of lower indices
            syncFiles(files, false);
            return last - size + 1;
        }
    }

    @Override
    public File[] deleteUnusedFiles() {
        try (final ExclusiveAccess access = new ExclusiveAccess()) {
            final List<File> unused = unusedFiles(access.layout);
            for (final File file : unused) {
                if (!file.delete()) {
                    throw new IllegalStateException("Deleting unused file " + file + " of queue " +
                            files.queueName() + " failed");
                }
            }
            return unused.toArray(new File[0]);
        }
    }

    /**
     * Returns the payload files of appender IDs without entries, and the rolled payload and header files after the
     * last one an entry refers to: finds the last entry of each appender ID with payload files, searching backwards
     * from the last entry, as the payload positions of an appender ID increase with the index.
     */
    private List<File> unusedFiles(final QueueLayoutConfig layout) {
        final File[][] payloadFiles = new File[AppenderIdPool.MAX_IDS][];
        final long[] lastPositions = new long[AppenderIdPool.MAX_IDS];
        int pending = 0;
        for (int id = 0; id < AppenderIdPool.MAX_IDS; id++) {
            final File file = files.payloadFile(id);
            payloadFiles[id] = layout.rollPayloadFiles() ? RollingFiles.listFiles(file) :
                    file.exists() ? new File[]{file} : new File[0];
            lastPositions[id] = -1;
            if (payloadFiles[id].length > 0) {
                pending++;
            }
        }
        final long lastIndex;
        try (final DynamicMapping header = readHeader(layout)) {
            lastIndex = Headers.binarySearchLastIndex(header, Index.FIRST);
            for (long index = lastIndex; index >= Index.FIRST && pending > 0; index--) {
                final long hdr = Headers.moveAndGetHeader(header, index);
                final int id = Headers.appenderId(hdr);
                if (lastPositions[id] < 0 && payloadFiles[id].length > 0) {
                    lastPositions[id] = Headers.payloadPosition(hdr);
                    pending--;
                }
            }
        }
        final List<File> unused = new ArrayList<>();
        for (int id = 0; id < AppenderIdPool.MAX_IDS; id++) {
            final long lastFileIndex = lastPositions[id] < 0 ? -1 : lastPositions[id] / layout.maxPayloadFileSize();
            for (final File file : payloadFiles[id]) {
                if (lastPositions[id] < 0 || layout.rollPayloadFiles() &&
                        RollingFiles.fileIndex(files.payloadFile(id), file) > lastFileIndex) {
                    unused.add(file);
                }
            }
        }
        if (layout.rollHeaderFile()) {
            final long lastFileIndex = lastIndex == Index.NULL ? -1 :
                    Headers.headerPositionForIndex(lastIndex) / layout.maxHeaderFileSize();
            for (final File file : RollingFiles.listFiles(files.headerFile())) {
                if (RollingFiles.fileIndex(files.headerFile(), file) > lastFileIndex) {
                    unused.add(file);
                }
            }
        }
        return unused;
    }

    @Override
    public int[] releaseAllAppenderIds() {
        try (final AppenderIdPool idPool = openIdPool()) {
            final int[] released = new int[AppenderIdPool.MAX_IDS];
            int count = 0;
            for (int id = 0; id < AppenderIdPool.MAX_IDS; id++) {
                if (idPool.release(id)) {
                    released[count++] = id;
                }
            }
            return Arrays.copyOf(released, count);
        }
    }

    @Override
    public int[] releaseAppenderIds(final int... ids) {
        for (final int id : ids) {
            if (id < 0 || id >= AppenderIdPool.MAX_IDS) {
                throw new IllegalArgumentException("Invalid appender ID " + id + ", not in [0, " +
                        (AppenderIdPool.MAX_IDS - 1) + "]");
            }
        }
        try (final AppenderIdPool idPool = openIdPool()) {
            final int[] released = new int[ids.length];
            int count = 0;
            for (final int id : ids) {
                if (idPool.release(id)) {
                    released[count++] = id;
                }
            }
            return Arrays.copyOf(released, count);
        }
    }

    private AppenderIdPool openIdPool() {
        if (!files.metaFile().isFile()) {
            throw queueDoesNotExist();
        }
        return new AppenderIdPool(files.idPoolFile(), AppenderIdPool.MAX_IDS, defaults.lifecycleListener(),
                defaults.errorListener());
    }

    /**
     * Exclusive access to the queue while open: the exclusive lock of the meta file, so that opening the queue waits,
     * and all appender IDs, so that no appender can be created; closing releases all IDs.
     */
    private final class ExclusiveAccess implements AutoCloseable {
        final RandomAccessFile metaFile;
        final FileChannelLock metaLock;
        final AppenderIdPool idPool;
        final QueueLayoutConfigImpl layout;

        ExclusiveAccess() {
            final File file = files.metaFile();
            if (!file.isFile()) {
                throw queueDoesNotExist();
            }
            try {
                this.metaFile = new RandomAccessFile(file, "rw");
            } catch (final IOException e) {
                throw new IllegalStateException("Opening queue meta file " + file + " failed: " + e, e);
            }
            try {
                this.metaLock = lockExclusively(metaFile.getChannel(), file);
            } catch (final Throwable t) {
                Closeables.closeOnFailure(metaFile, t);
                throw t;
            }
            try {
                this.layout = readLayout(metaFile.getChannel(), file);
                this.idPool = openIdPool();
            } catch (final Throwable t) {
                unlockOnFailure(t);
                throw t;
            }
            try {
                claimAllIds(idPool, files.queueName());
            } catch (final Throwable t) {
                Closeables.closeOnFailure(idPool, t);
                unlockOnFailure(t);
                throw t;
            }
        }

        private FileChannelLock lockExclusively(final FileChannel channel, final File file) {
            final FileChannelLock lock;
            try {
                lock = FileChannelLock.create(channel);
            } catch (final IOException e) {
                throw new IllegalStateException("Locking queue meta file " + file + " failed: " + e, e);
            }
            try {
                lock.lock();
            } catch (final Throwable t) {
                Closeables.closeOnFailure(lock, t);
                throw t;
            }
            return lock;
        }

        private QueueLayoutConfigImpl readLayout(final FileChannel channel, final File file) {
            final QueueLayoutConfig stored;
            try {
                stored = QueueMetaFile.read(file, channel);
            } catch (final IOException e) {
                throw new IllegalStateException("Reading queue meta file " + file + " failed: " + e, e);
            }
            if (stored == null) {
                throw queueDoesNotExist();
            }
            return QueueLayoutConfigImpl.of(stored);
        }

        private void unlockOnFailure(final Throwable failure) {
            metaLock.unlock();
            Closeables.closeOnFailure(metaLock, failure);
            Closeables.closeOnFailure(metaFile, failure);
        }

        void writeLayout(final QueueLayoutConfig newLayout) {
            try {
                QueueMetaFile.rewriteFlags(metaFile.getChannel(), newLayout);
            } catch (final IOException e) {
                throw new IllegalStateException("Writing queue meta file " + files.metaFile() + " failed: " + e, e);
            }
        }

        @Override
        public void close() {
            for (int id = 0; id < AppenderIdPool.MAX_IDS; id++) {
                idPool.release(id);
            }
            idPool.close();
            metaLock.unlock();
            try {
                metaLock.close();
                metaFile.close();
            } catch (final IOException e) {
                throw new IllegalStateException("Closing queue meta file " + files.metaFile() + " failed: " + e, e);
            }
        }
    }

    /** Acquires all IDs, failing if any is held, after releasing those it acquired */
    private static void claimAllIds(final AppenderIdPool pool, final String queueName) {
        final boolean[] acquired = new boolean[AppenderIdPool.MAX_IDS];
        int id;
        while ((id = pool.tryAcquire()) != AtomicIdBitSet.NO_ID) {
            acquired[id] = true;
        }
        final List<Integer> held = new ArrayList<>();
        for (id = 0; id < acquired.length; id++) {
            if (!acquired[id]) {
                held.add(id);
            }
        }
        if (!held.isEmpty()) {
            for (id = 0; id < acquired.length; id++) {
                if (acquired[id]) {
                    pool.release(id);
                }
            }
            throw new IllegalStateException("Appender IDs " + held + " are held by appenders of queue " + queueName +
                    ": close them first, or release them if they are no longer running");
        }
    }

    /**
     * Computes and stores the checksum of every entry up to the first empty header, and returns the entry count.
     */
    private long checksumAllEntries(final QueueLayoutConfig layout) {
        final MutableMemoryBuffer indexBuffer = MemoryBuffers.allocateDirect(Long.BYTES);
        return forEachEntry(layout,
                (file, config) -> Mappings.dynamicMutableMapping(file, OpenMode.READ_WRITE, config),
                (payload, index) -> storeChecksum(payload.buffer(), index, layout.maxEntryLength(), indexBuffer));
    }

    /**
     * Passes the payload mapping of every entry up to the first empty header to the given consumer, moved to the
     * entry, through mappings created on demand with a synchronous mapping strategy, and returns the entry count.
     */
    private <M extends DynamicMapping> long forEachEntry(final QueueLayoutConfig layout,
                                                         final BiFunction<File, MappingConfig, M> payloadMappings,
                                                         final ObjLongConsumer<? super M> consumer) {
        final QueueConfig config = QueueLayoutConfigs.applyLayout(defaults, layout);
        final MappingConfig payloadConfig = payloadMappingConfig(config, MappingStrategyConfig.getDefaultSync(),
                config.pollerConfig().maxOpenPayloadFiles(), 0, false);
        final List<M> payloads = new ArrayList<>(Collections.nCopies(AppenderIdPool.MAX_IDS, null));
        try (final DynamicMapping header = readHeader(layout)) {
            long index = Index.FIRST;
            long hdr;
            while ((hdr = Headers.probeHeader(header, index)) != NULL_HEADER) {
                final int appenderId = Headers.appenderId(hdr);
                M payload = payloads.get(appenderId);
                if (payload == null) {
                    payload = payloadMappings.apply(files.payloadFile(appenderId), payloadConfig);
                    payloads.set(appenderId, payload);
                }
                final long position = Headers.payloadPosition(hdr);
                if (!payload.moveTo(position, DynamicMapping.STRETCH_LENGTH)) {
                    throw new IllegalStateException("Moving to payload position " + position + " of entry " + index +
                            " failed for queue " + files.queueName());
                }
                consumer.accept(payload, index);
                index++;
            }
            return index;
        } finally {
            for (final M payload : payloads) {
                if (payload != null) {
                    payload.close();
                }
            }
        }
    }

    /** Returns a read-only header mapping with a synchronous mapping strategy */
    private DynamicMapping readHeader(final QueueLayoutConfig layout) {
        final QueueConfig config = QueueLayoutConfigs.applyLayout(defaults, layout);
        return Mappings.dynamicMapping(files.headerFile(), OpenMode.READ_ONLY_LAZY, headerMappingConfig(config,
                MappingStrategyConfig.getDefaultSync(), config.pollerConfig().maxOpenHeaderFiles(), 0, false));
    }

    private void storeChecksum(final MutableMemoryBuffer buffer, final long index, final int maxEntryLength,
                               final MutableMemoryBuffer indexBuffer) {
        final int length = entryLength(buffer, maxEntryLength);
        if (length < 0) {
            throw new IllegalStateException("Invalid length " + buffer.getInt(EntryHeaderFlyweight.OFFSET_LENGTH) +
                    " of entry " + index + " of queue " + files.queueName());
        }
        final int checksum = EntryHeaderFlyweight.checksum(EntryHeaderFlyweight.dataChecksum(buffer, length), index,
                indexBuffer, 0);
        buffer.putInt(EntryHeaderFlyweight.OFFSET_CHECKSUM, checksum);
    }

    /** Returns the data length of the entry at the buffer start, or -1 if it is invalid */
    private static int entryLength(final MemoryBuffer buffer, final int maxEntryLength) {
        final int length = buffer.getInt(EntryHeaderFlyweight.OFFSET_LENGTH);
        return length >= 0 && length <= Math.min(maxEntryLength, buffer.capacity() - EntryHeader.HEADER_LENGTH)
                ? length : -1;
    }

    /**
     * Forces the queue files to disk, with or without the meta file, after their mappings were closed: the page cache
     * holds the pages written through the mappings, which fsync writes on Linux and macOS.
     */
    private static void syncFiles(final QueueFiles queue, final boolean metaFile) {
        //TODO msync through the mappings once mappings can sync, so that it also holds on Windows
        for (final File file : queue.listFiles()) {
            if (metaFile || !file.equals(queue.metaFile())) {
                try (final FileChannel channel = FileChannel.open(file.toPath(), StandardOpenOption.WRITE)) {
                    channel.force(true);
                } catch (final IOException e) {
                    throw new IllegalStateException("Syncing queue file " + file + " failed: " + e, e);
                }
            }
        }
    }
}
