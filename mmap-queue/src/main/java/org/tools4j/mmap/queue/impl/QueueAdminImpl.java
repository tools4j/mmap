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
import java.util.List;
import java.util.function.LongConsumer;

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
            syncQueueFiles();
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

        void writeLayout(final QueueLayoutConfigImpl newLayout) {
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
     * Computes and stores the checksum of every entry up to the first empty header, through payload mappings created
     * on demand with a synchronous mapping strategy, and returns the entry count.
     */
    private long checksumAllEntries(final QueueLayoutConfig layout) {
        final MutableMemoryBuffer indexBuffer = MemoryBuffers.allocateDirect(Long.BYTES);
        final QueueConfig config = QueueLayoutConfigs.applyLayout(defaults, layout);
        final MappingStrategyConfig sync = MappingStrategyConfig.getDefaultSync();
        final MappingConfig payloadConfig = payloadMappingConfig(config, sync,
                config.pollerConfig().maxOpenPayloadFiles(), 0, false);
        final DynamicMutableMapping[] payloads = new DynamicMutableMapping[AppenderIdPool.MAX_IDS];
        try (final DynamicMapping header = Mappings.dynamicMapping(files.headerFile(), OpenMode.READ_ONLY_LAZY,
                headerMappingConfig(config, sync, config.pollerConfig().maxOpenHeaderFiles(), 0, false))) {
            long index = Index.FIRST;
            long hdr;
            while ((hdr = Headers.probeHeader(header, index)) != NULL_HEADER) {
                final int appenderId = Headers.appenderId(hdr);
                if (payloads[appenderId] == null) {
                    payloads[appenderId] = Mappings.dynamicMutableMapping(files.payloadFile(appenderId),
                            OpenMode.READ_WRITE, payloadConfig);
                }
                final DynamicMutableMapping payload = payloads[appenderId];
                final long position = Headers.payloadPosition(hdr);
                if (!payload.moveTo(position, DynamicMapping.STRETCH_LENGTH)) {
                    throw new IllegalStateException("Moving to payload position " + position + " of entry " + index +
                            " failed for queue " + files.queueName());
                }
                storeChecksum(payload.buffer(), index, layout.maxEntryLength(), indexBuffer);
                index++;
            }
            return index;
        } finally {
            for (final DynamicMutableMapping payload : payloads) {
                if (payload != null) {
                    payload.close();
                }
            }
        }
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
     * Forces all queue files but the meta file to disk, after their mappings were closed: the page cache holds the
     * pages written through the mappings, which fsync writes on Linux and macOS.
     */
    private void syncQueueFiles() {
        //TODO msync through the mappings once mappings can sync, so that it also holds on Windows
        for (final File file : files.listFiles()) {
            if (!file.equals(files.metaFile())) {
                try (final FileChannel channel = FileChannel.open(file.toPath(), StandardOpenOption.WRITE)) {
                    channel.force(true);
                } catch (final IOException e) {
                    throw new IllegalStateException("Syncing queue file " + file + " failed: " + e, e);
                }
            }
        }
    }
}
