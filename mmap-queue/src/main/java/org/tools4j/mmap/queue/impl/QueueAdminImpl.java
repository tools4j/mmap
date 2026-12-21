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

import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;
import org.tools4j.mmap.core.internal.Closeables;
import org.tools4j.mmap.core.internal.FileChannels;
import org.tools4j.mmap.core.internal.LockFile;
import org.tools4j.mmap.mapping.api.DynamicMapping;
import org.tools4j.mmap.mapping.api.DynamicMutableMapping;
import org.tools4j.mmap.mapping.api.Mappings;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.mapping.config.MappingConfig;
import org.tools4j.mmap.mapping.config.MappingStrategyConfig;
import org.tools4j.mmap.mapping.impl.RollingFiles;
import org.tools4j.mmap.queue.admin.EntryInspector;
import org.tools4j.mmap.queue.admin.QueueAdmin;
import org.tools4j.mmap.queue.admin.QueueStatus;
import org.tools4j.mmap.queue.admin.RepairDecider;
import org.tools4j.mmap.queue.admin.RepairStrategy;
import org.tools4j.mmap.queue.api.Appender;
import org.tools4j.mmap.queue.api.Entry;
import org.tools4j.mmap.queue.api.EntryIterator;
import org.tools4j.mmap.queue.api.Index;
import org.tools4j.mmap.queue.api.IndexReader;
import org.tools4j.mmap.queue.api.IterableContext;
import org.tools4j.mmap.queue.api.Queue;
import org.tools4j.mmap.queue.config.ChecksumMode;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.QueueLayoutConfig;
import org.tools4j.mmap.queue.config.SyncMode;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import java.util.function.ObjLongConsumer;
import java.util.function.Predicate;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.queue.impl.Headers.NULL_HEADER;
import static org.tools4j.mmap.queue.impl.QueueMappingConfigs.headerMappingConfig;
import static org.tools4j.mmap.queue.impl.QueueMappingConfigs.payloadMappingConfig;

/**
 * The {@link QueueAdmin}: reading operations open the queue read-only, changing operations hold the open lock and the
 * writer lock of the queue exclusively while they run, through an {@link ExclusiveAccess}.
 */
public final class QueueAdminImpl implements QueueAdmin {
    /** Suffix of the directory inside the queue directory that a compaction copies the queue to */
    private static final String COPYING = ".compacting";
    /** Suffix of the directory the copy is renamed to once the queue files are deleted */
    private static final String COPIED = ".compacted";
    private final File directory;
    private final QueueFiles files;
    private final QueueConfig defaults = QueueConfig.getDefault();

    public QueueAdminImpl(final File directory) {
        this.directory = requireNonNull(directory);
        this.files = new QueueFiles(directory);
        if (QueueMetaFile.read(files, true) == null) {
            throw queueDoesNotExist();
        }
    }

    @Override
    public QueueLayoutConfig layout() {
        final QueueLayoutConfig layout = QueueMetaFile.read(files);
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
    public QueueStatus status() {
        return QueueInspection.status(files, defaults);
    }

    @Override
    public long inspect(final long fromIndex, final EntryInspector inspector) {
        return QueueInspection.inspect(files, defaults, fromIndex, inspector);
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
        try (final ExclusiveAccess access = exclusiveAccess()) {
            if (access.layout.checksumMode() == ChecksumMode.ON) {
                return 0;
            }
            final long entries = checksumAllEntries(access.layout);
            access.writeLayout(access.layout.withChecksumMode(ChecksumMode.ON));
            return entries;
        }
    }

    @Override
    public void disableChecksums() {
        try (final ExclusiveAccess access = exclusiveAccess()) {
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
            try (final ExclusiveAccess access = exclusiveAccess()) {
                return copyEntries(access.layout, directory, layout == null ? access.layout : layout, filter,
                        removedEntries);
            }
        }
        final QueueLayoutConfig source = layout();
        return copyEntries(source, directory, layout == null ? source : layout, filter, removedEntries);
    }

    /**
     * Appends the entries up to the first empty header that the filter keeps to a new queue created with the given
     * layout, validating their checksums, and syncs the new queue: through its appender if it syncs, waiting as long
     * as syncing takes, else by forcing its files to disk after closing it; deletes the new queue if this fails.
     */
    private long copyEntries(final QueueLayoutConfig source, final File directory, final QueueLayoutConfig layout,
                             final Predicate<? super Entry> filter, final LongConsumer removedEntries) {
        final boolean createdDirectory = !directory.exists();
        final QueueFiles target = new QueueFiles(directory);
        final Queue queue = Queue.open(directory, OpenMode.CREATE, QueueLayoutConfigs.applyLayout(defaults, layout));
        try {
            final boolean syncing = queue.layout().syncMode() == SyncMode.ON;
            final boolean checksums = source.checksumMode() == ChecksumMode.ON;
            final int maxEntryLength = queue.layout().maxEntryLength();
            final EntryFlyweight entry = new EntryFlyweight();
            final long[] copied = {0};
            try (final Appender appender = queue.createAppender()) {
                forEachEntry(source, (file, config) -> Mappings.dynamicMapping(file, OpenMode.READ_ONLY, config),
                        payload -> {}, (payload, index) -> {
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
                if (syncing) {
                    appender.sync(Long.MAX_VALUE, TimeUnit.NANOSECONDS);
                }
            }
            queue.close();
            if (!syncing) {
                target.syncFiles();
            }
            FileChannels.forceDirectory(directory);
            if (createdDirectory) {
                FileChannels.forceDirectory(directory.getAbsoluteFile().getParentFile());
            }
            return copied[0];
        } catch (final Throwable t) {
            Closeables.closeOnFailure(queue, t);
            deleteOnFailure(target, createdDirectory ? directory : null, t);
            throw t;
        }
    }

    /** Deletes the data and lock files of a queue whose creation failed, and its directory if not null */
    private static void deleteOnFailure(final QueueFiles queue, final File directory, final Throwable failure) {
        for (final File file : QueueFiles.listFilesAndLockFiles(queue.directory())) {
            if (!file.delete()) {
                failure.addSuppressed(new IllegalStateException("Deleting file " + file + " failed"));
            }
        }
        if (directory != null && !directory.delete()) {
            failure.addSuppressed(new IllegalStateException("Deleting directory " + directory + " failed"));
        }
    }

    @Override
    public long compact() {
        return compactQueue(null, entry -> true, index -> {});
    }

    @Override
    public long compact(final QueueLayoutConfig layout, final Predicate<? super Entry> filter,
                        final LongConsumer removedEntries) {
        return compactQueue(requireNonNull(layout), requireNonNull(filter), requireNonNull(removedEntries));
    }

    /** Compacts the queue with the given layout, or the current layout if null */
    private long compactQueue(final QueueLayoutConfig layout, final Predicate<? super Entry> filter,
                              final LongConsumer removedEntries) {
        try (final ExclusiveAccess access = exclusiveAccess()) {
            return compact(access, layout == null ? access.layout : layout, filter, removedEntries);
        }
    }

    @Override
    public long deleteEntries(final long... indices) {
        final long[] sorted = Arrays.stream(indices).sorted().distinct().toArray();
        try (final ExclusiveAccess access = exclusiveAccess()) {
            if (sorted.length == 0) {
                return 0;
            }
            final long size = size(access.layout);
            if (sorted[0] < 0 || sorted[sorted.length - 1] >= size) {
                throw new IllegalArgumentException("Invalid index " + (sorted[0] < 0 ? sorted[0] :
                        sorted[sorted.length - 1]) + ", not in [0, " + (size - 1) + "]");
            }
            compact(access, access.layout, entry -> Arrays.binarySearch(sorted, entry.index()) < 0, index -> {});
            return sorted.length;
        }
    }

    private long size(final QueueLayoutConfig layout) {
        try (final DynamicMapping header = readHeader(layout)) {
            return Headers.binarySearchLastIndex(header, Index.FIRST) + 1;
        }
    }

    /**
     * Copies the queue into the copying directory inside the queue directory, deleting what an interrupted compaction
     * left there, then sets the compacting flag, the commit point, and completes the compaction.
     */
    private long compact(final ExclusiveAccess access, final QueueLayoutConfig layout,
                         final Predicate<? super Entry> filter, final LongConsumer removedEntries) {
        final File copying = compactionDirectory(COPYING);
        final File copied = compactionDirectory(COPIED);
        deleteDirectory(copying);
        deleteDirectory(copied);
        final long entries = copyEntries(access.layout, copying, layout, filter, removedEntries);
        access.markCompacting();
        completeCompaction(access);
        return entries;
    }

    /**
     * Completes a compaction whose copy is complete and whose compacting flag is set, also one that was interrupted,
     * each step being repeatable: deletes the queue files but the meta and ID pool files while the copy is in the
     * copying directory, then renames it to the copied directory, moves the copied files from there into the queue
     * directory, named after the queue, and finally rewrites the meta file with the layout of the copy, clearing the
     * flag. The lock files of the queue are kept, as the open lock is held, and those of the copy deleted with it.
     */
    private void completeCompaction(final ExclusiveAccess access) {
        final File copying = compactionDirectory(COPYING);
        final File copied = compactionDirectory(COPIED);
        if (copying.isDirectory()) {
            for (final File file : files.listFiles()) {
                if (!file.equals(files.metaFile()) && !file.equals(files.idPoolFile())) {
                    delete(file);
                }
            }
            move(copying, copied);
        }
        if (!copied.isDirectory()) {
            throw new IllegalStateException("Compaction of queue " + files.queueName() + " cannot be completed, " +
                    "its copy is missing: " + copied);
        }
        final QueueFiles copy = new QueueFiles(copying);
        final QueueLayoutConfigImpl layout = QueueMetaFile.read(new File(copied, copy.metaFile().getName()),
                new File(copied, copy.openLockFile().getName()), false);
        if (layout == null) {
            throw new IllegalStateException("Compaction of queue " + files.queueName() + " cannot be completed, " +
                    "the meta file of its copy is missing in " + copied);
        }
        final String copyPrefix = copy.queueName() + "_";
        for (final File file : QueueFiles.listFiles(copied)) {
            final String name = file.getName();
            if (!name.equals(copy.metaFile().getName()) && !name.equals(copy.idPoolFile().getName())) {
                assert name.startsWith(copyPrefix) : name;
                move(file, new File(directory, files.queueName() + "_" + name.substring(copyPrefix.length())));
            }
        }
        //the deletes, the rename and the moves are durable before the queue can be opened again
        FileChannels.forceDirectory(directory);
        access.completeCompacting(layout);
        deleteDirectory(copied);
    }

    private File compactionDirectory(final String suffix) {
        return new File(directory, files.queueName() + suffix);
    }

    /**
     * Deletes the data and lock files of the queue in the directory and the directory, if it exists; only for the
     * directories of a compaction, which no other process uses, as the open lock of the queue is held
     */
    private static void deleteDirectory(final File directory) {
        if (directory.isDirectory()) {
            for (final File file : QueueFiles.listFilesAndLockFiles(directory)) {
                delete(file);
            }
            delete(directory);
        }
    }

    private static void delete(final File file) {
        if (!file.delete()) {
            throw new IllegalStateException("Deleting " + file + " failed");
        }
    }

    private static void move(final File source, final File target) {
        try {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE);
        } catch (final IOException e) {
            throw new IllegalStateException("Moving " + source + " to " + target + " failed: " + e, e);
        }
    }

    @Override
    public long truncate(final long size) {
        if (size < 0) {
            throw new IllegalArgumentException("Invalid size " + size + ", must not be negative");
        }
        try (final ExclusiveAccess access = exclusiveAccess()) {
            if (size > Index.MAX) {
                return 0;
            }
            final QueueConfig config = QueueLayoutConfigs.applyLayout(defaults, access.layout);
            final long last;
            try (final DynamicMutableMapping header = Mappings.dynamicMutableMapping(files.headerFile(),
                    OpenMode.OPEN_OR_CREATE, headerMappingConfig(config, MappingStrategyConfig.getDefaultSync(),
                            config.appenderConfig().maxOpenHeaderFiles(), 0, false))) {
                last = Headers.binarySearchLastIndex(header, size);
                Headers.clearHeaders(header, size, last, files.queueName());
            }
            return last == Index.NULL ? 0 : last - size + 1;
        }
    }

    @Override
    public long repair(final RepairStrategy strategy) {
        requireNonNull(strategy);
        try (final ExclusiveAccess access = exclusiveAccess()) {
            return QueueRepair.repair(files, QueueLayoutConfigs.applyLayout(defaults, access.layout), strategy,
                    access::markRepairing, access::clearRepairing);
        }
    }

    @Override
    public long repair(final RepairDecider decider) {
        requireNonNull(decider);
        try (final ExclusiveAccess access = exclusiveAccess()) {
            return QueueRepair.repair(files, QueueLayoutConfigs.applyLayout(defaults, access.layout), decider,
                    access::markRepairing, access::clearRepairing);
        }
    }

    @Override
    public File[] deleteUnusedFiles() {
        try (final ExclusiveAccess access = exclusiveAccess()) {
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
            return idPool.releaseAll();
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

    @Override
    public File[] breakLocks() {
        if (!files.metaFile().isFile()) {
            throw queueDoesNotExist();
        }
        return QueueLocks.breakLocks(files);
    }

    private AppenderIdPool openIdPool() {
        if (!files.metaFile().isFile()) {
            throw queueDoesNotExist();
        }
        return new AppenderIdPool(files.idPoolFile(), AppenderIdPool.MAX_IDS, defaults.lifecycleListener(),
                defaults.errorListener());
    }

    /**
     * Returns exclusive access to the queue, after completing a compaction that was interrupted after its copy was
     * complete, or a repair that was interrupted after its journal was complete. Their flags are mutually exclusive;
     * if both were set, the compaction would win, as it replaces the queue files, the repair journal included.
     */
    private ExclusiveAccess exclusiveAccess() {
        final ExclusiveAccess access = new ExclusiveAccess();
        try {
            if (access.compacting) {
                completeCompaction(access);
            } else if (access.repairing) {
                QueueRepair.complete(files, QueueLayoutConfigs.applyLayout(defaults, access.layout),
                        access::clearRepairing);
            }
        } catch (final Throwable t) {
            Closeables.closeOnFailure(access, t);
            throw t;
        }
        return access;
    }

    /** Reads a flag of the meta file from its channel */
    @FunctionalInterface
    private interface FlagReader {
        boolean read(FileChannel channel) throws IOException;
    }

    /**
     * Exclusive access to the queue while open: the open lock held exclusively, so that opening the queue waits, and
     * the writer lock, so that no writer is alive, and so no appender; closing releases both.
     */
    private final class ExclusiveAccess implements AutoCloseable {
        final QueueOpenLock openLock;
        final LockFile writerLock;
        final RandomAccessFile metaFile;
        QueueLayoutConfigImpl layout;
        boolean compacting;
        boolean repairing;

        ExclusiveAccess() {
            final File file = files.metaFile();
            if (!file.isFile()) {
                throw queueDoesNotExist();
            }
            this.openLock = QueueOpenLock.lockExclusively(files.openLockFile());
            try {
                this.writerLock = lockWriterLock();
            } catch (final Throwable t) {
                Closeables.closeOnFailure(openLock, t);
                throw t;
            }
            try {
                this.metaFile = new RandomAccessFile(file, "rw");
            } catch (final IOException e) {
                final IllegalStateException failure = new IllegalStateException("Opening queue meta file " + file +
                        " failed: " + e, e);
                unlockOnFailure(failure);
                throw failure;
            }
            try {
                this.layout = readLayout(metaFile.getChannel(), file);
                this.compacting = readFlag(QueueMetaFile::compacting, file);
                this.repairing = readFlag(QueueMetaFile::repairing, file);
            } catch (final Throwable t) {
                Closeables.closeOnFailure(metaFile, t);
                unlockOnFailure(t);
                throw t;
            }
        }

        /** Takes the writer lock exclusively, failing if a writer is alive */
        private LockFile lockWriterLock() {
            final LockFile lock;
            try {
                lock = LockFile.openReadWrite(files.writerLockFile());
            } catch (final IOException e) {
                throw new IllegalStateException("Opening queue writer lock file " + files.writerLockFile() +
                        " failed: " + e, e);
            }
            final boolean locked;
            try {
                locked = lock.tryLock();
            } catch (final Throwable t) {
                Closeables.closeOnFailure(lock, t);
                throw t;
            }
            if (!locked) {
                final IllegalStateException failure = new IllegalStateException("Queue " + files.queueName() +
                        " is open for writing: close the queue instances opened for writing first");
                Closeables.closeOnFailure(lock, failure);
                throw failure;
            }
            return lock;
        }

        private QueueLayoutConfigImpl readLayout(final FileChannel channel, final File file) {
            final QueueLayoutConfigImpl stored;
            try {
                stored = QueueMetaFile.read(file, channel, true);
            } catch (final IOException e) {
                throw new IllegalStateException("Reading queue meta file " + file + " failed: " + e, e);
            }
            if (stored == null) {
                throw queueDoesNotExist();
            }
            return stored;
        }

        private boolean readFlag(final FlagReader reader, final File file) {
            try {
                return reader.read(metaFile.getChannel());
            } catch (final IOException e) {
                throw new IllegalStateException("Reading queue meta file " + file + " failed: " + e, e);
            }
        }

        private void unlockOnFailure(final Throwable failure) {
            Closeables.closeOnFailure(this::unlockWriterLock, failure);
            Closeables.closeOnFailure(openLock, failure);
        }

        private void unlockWriterLock() {
            writerLock.unlock();
            try {
                writerLock.close();
            } catch (final IOException e) {
                throw new IllegalStateException("Closing queue writer lock file " + files.writerLockFile() +
                        " failed: " + e, e);
            }
        }

        void writeLayout(final QueueLayoutConfig newLayout) {
            try {
                QueueMetaFile.rewriteFlags(metaFile.getChannel(), newLayout);
            } catch (final IOException e) {
                throw new IllegalStateException("Writing queue meta file " + files.metaFile() + " failed: " + e, e);
            }
        }

        /** Rewrites the layout with the compacting flag set, the commit point of a compaction */
        void markCompacting() {
            rewriteCompacting(layout);
            compacting = true;
        }

        /** Rewrites the layout with the compacting flag set, and then clears the flag, completing a compaction */
        void completeCompacting(final QueueLayoutConfigImpl newLayout) {
            rewriteCompacting(newLayout);
            writeLayout(newLayout);
            layout = newLayout;
            compacting = false;
            repairing = false;
        }

        /** Rewrites the flags with the repairing flag set, the commit point of a repair moving entries */
        void markRepairing() {
            rewriteRepairing(true);
        }

        /** Rewrites the flags with the repairing flag cleared, completing a repair moving entries */
        void clearRepairing() {
            rewriteRepairing(false);
        }

        private void rewriteRepairing(final boolean set) {
            try {
                QueueMetaFile.rewriteFlags(metaFile.getChannel(), layout, set);
            } catch (final IOException e) {
                throw new IllegalStateException("Writing queue meta file " + files.metaFile() + " failed: " + e, e);
            }
            repairing = set;
        }

        private void rewriteCompacting(final QueueLayoutConfig newLayout) {
            try {
                QueueMetaFile.rewrite(metaFile.getChannel(), newLayout, true);
            } catch (final IOException e) {
                throw new IllegalStateException("Writing queue meta file " + files.metaFile() + " failed: " + e, e);
            }
        }

        @Override
        public void close() {
            try {
                metaFile.close();
            } catch (final IOException e) {
                final IllegalStateException failure = new IllegalStateException("Closing queue meta file " +
                        files.metaFile() + " failed: " + e, e);
                unlockOnFailure(failure);
                throw failure;
            }
            try {
                unlockWriterLock();
            } catch (final Throwable t) {
                Closeables.closeOnFailure(openLock, t);
                throw t;
            }
            openLock.close();
        }
    }

    /**
     * Computes and stores the checksum of every entry up to the first empty header, syncing them to disk, and returns
     * the entry count.
     */
    private long checksumAllEntries(final QueueLayoutConfig layout) {
        final MutableMemoryBuffer indexBuffer = MemoryBuffers.allocateDirect(Long.BYTES);
        return forEachEntry(layout,
                (file, config) -> Mappings.dynamicMutableMapping(file, OpenMode.READ_WRITE, config),
                QueueAdminImpl::syncRegion,
                (payload, index) -> storeChecksum(payload.buffer(), index, layout.maxEntryLength(), indexBuffer));
    }

    /** Syncs the whole region of the payload mapping, with the overlap, into which its last entry may reach */
    private static void syncRegion(final DynamicMutableMapping payload) {
        payload.moveTo(payload.regionMetrics().regionPosition(payload.position()), DynamicMapping.STRETCH_LENGTH);
        payload.sync();
    }

    /**
     * Passes the payload mapping of every entry up to the first empty header to the given consumer, moved to the
     * entry, through mappings created on demand with a synchronous mapping strategy, and returns the entry count;
     * passes a payload mapping to the region leaver before it moves to another region, and before it is closed if all
     * entries were passed.
     */
    private <M extends DynamicMapping> long forEachEntry(final QueueLayoutConfig layout,
                                                         final BiFunction<File, MappingConfig, M> payloadMappings,
                                                         final Consumer<? super M> regionLeaver,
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
                if (payload.isMapped() && payload.regionMetrics().regionPosition(position) !=
                        payload.regionMetrics().regionPosition(payload.position())) {
                    regionLeaver.accept(payload);
                }
                if (!payload.moveTo(position, DynamicMapping.STRETCH_LENGTH)) {
                    throw new IllegalStateException("Moving to payload position " + position + " of entry " + index +
                            " failed for queue " + files.queueName());
                }
                consumer.accept(payload, index);
                index++;
            }
            for (final M payload : payloads) {
                if (payload != null) {
                    regionLeaver.accept(payload);
                }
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
        final int length = EntryHeaderFlyweight.validLength(buffer, maxEntryLength);
        if (length < 0) {
            throw new IllegalStateException("Invalid length " + buffer.getInt(EntryHeaderFlyweight.OFFSET_LENGTH) +
                    " of entry " + index + " of queue " + files.queueName());
        }
        final int checksum = EntryHeaderFlyweight.checksum(EntryHeaderFlyweight.dataChecksum(buffer, length), index,
                indexBuffer, 0);
        buffer.putInt(EntryHeaderFlyweight.OFFSET_CHECKSUM, checksum);
    }
}
