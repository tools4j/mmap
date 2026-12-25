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
import org.tools4j.mmap.core.function.LongLongConsumer;
import org.tools4j.mmap.core.internal.FileChannels;
import org.tools4j.mmap.mapping.api.DynamicMapping;
import org.tools4j.mmap.mapping.api.DynamicMutableMapping;
import org.tools4j.mmap.mapping.api.Mappings;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.mapping.config.MappingConfig;
import org.tools4j.mmap.mapping.config.MappingStrategyConfig;
import org.tools4j.mmap.mapping.impl.RollingFiles;
import org.tools4j.mmap.queue.config.QueueConfig;

import java.io.File;

import static java.util.Objects.requireNonNull;

/**
 * The journal of a repair moving entries, written ahead to the {@linkplain QueueFiles#repairJournalFile() journal file}
 * and synced before the repairing flag of the meta file is set, the commit point of the repair, so that an interrupted
 * repair is completed from it: the headers to write from the start index on, the entries' checksums stored anew for
 * their indices, and the end index of the queue before the repair, up to which the headers after them are cleared.
 * Applying it is repeatable, as it never depends on the headers it overwrites.
 * <p>
 * The file is little-endian, of 8-byte slots, without magic, as it is only read while the repairing flag is set:
 * <pre>
 *     position  slot
 *            0  start index
 *            8  end index before the repair
 *           16  number n of headers
 *     24 + 8*k  header k, for index start + k, for k in [0, n)
 * </pre>
 * It is written and read through a mapping with the system defaults of mappings, so that system properties can adjust
 * it, and a synchronous mapping strategy; one expandable file, whose max size is precomputed from the header files:
 * the journal holds at most one header per index found there, of 8 bytes as in the header files.
 * <p>
 * Allocates the mapping, once per repair moving entries, not on a hot path; nothing per header.
 */
final class RepairJournal {
    private static final long START_INDEX_POSITION = 0;
    private static final long OLD_END_INDEX_POSITION = START_INDEX_POSITION + Long.BYTES;
    private static final long HEADER_COUNT_POSITION = OLD_END_INDEX_POSITION + Long.BYTES;
    private static final long HEADERS_POSITION = HEADER_COUNT_POSITION + Long.BYTES;

    private final QueueFiles files;
    private final MappingConfig config;
    private final long startIndex;
    private final long oldEndIndex;
    private final long headerCount;

    private RepairJournal(final QueueFiles files,
                          final MappingConfig config,
                          final long startIndex,
                          final long oldEndIndex,
                          final long headerCount) {
        this.files = requireNonNull(files);
        this.config = requireNonNull(config);
        this.startIndex = startIndex;
        this.oldEndIndex = oldEndIndex;
        this.headerCount = headerCount;
    }

    /**
     * Creates a writer of a new journal, deleting the journal file of an earlier repair if it exists.
     *
     * @param files       the queue files
     * @param queueConfig the queue config with the layout of the queue applied
     * @param startIndex  the index of the first header to write
     * @return the writer
     * @throws IllegalStateException if deleting the earlier journal file or mapping fails
     */
    static Writer create(final QueueFiles files, final QueueConfig queueConfig, final long startIndex) {
        delete(files);
        return new Writer(files, mappingConfig(files, queueConfig), startIndex);
    }

    /**
     * Reads the journal of a repair that was interrupted after its repairing flag was set.
     *
     * @param files       the queue files
     * @param queueConfig the queue config with the layout of the queue applied
     * @return the journal
     * @throws IllegalStateException if the journal file is missing or invalid, or if mapping fails
     */
    static RepairJournal read(final QueueFiles files, final QueueConfig queueConfig) {
        if (!files.repairJournalFile().isFile()) {
            throw new IllegalStateException("Repair of queue '" + files.queueName() + "' cannot be completed, its " +
                    "journal file is missing: " + files.repairJournalFile());
        }
        final MappingConfig config = mappingConfig(files, queueConfig);
        try (final DynamicMapping journal = Mappings.dynamicMapping(files.repairJournalFile(), OpenMode.READ_ONLY,
                config)) {
            final long headerCount = read(journal, HEADER_COUNT_POSITION, files);
            if (headerCount <= 0) {
                throw invalid(files);
            }
            return new RepairJournal(files, config, read(journal, START_INDEX_POSITION, files),
                    read(journal, OLD_END_INDEX_POSITION, files), headerCount);
        }
    }

    /**
     * Deletes the journal file if it exists.
     *
     * @param files the queue files
     * @throws IllegalStateException if deleting fails
     */
    static void delete(final QueueFiles files) {
        final File file = files.repairJournalFile();
        if (file.exists() && !file.delete()) {
            throw new IllegalStateException("Deleting repair journal file " + file + " failed");
        }
    }

    long oldEndIndex() {
        return oldEndIndex;
    }

    /**
     * Returns the end index of the queue after the repair, after the last header written.
     *
     * @return the end index after the repair
     */
    long newEndIndex() {
        return startIndex + headerCount;
    }

    /**
     * Passes each header with its index to the consumer, in index order, read through a mapping of the journal file.
     *
     * @param consumer the consumer of index and header
     * @throws IllegalStateException if the journal file is invalid, or if mapping fails
     */
    void forEachHeader(final LongLongConsumer consumer) {
        try (final DynamicMapping journal = Mappings.dynamicMapping(files.repairJournalFile(), OpenMode.READ_ONLY,
                config)) {
            for (long k = 0; k < headerCount; k++) {
                consumer.accept(startIndex + k, read(journal, HEADERS_POSITION + k * Long.BYTES, files));
            }
        }
    }

    private static long read(final DynamicMapping journal, final long position, final QueueFiles files) {
        if (!journal.moveTo(position, Long.BYTES)) {
            throw invalid(files);
        }
        return journal.buffer().getLong(0);
    }

    private static IllegalStateException invalid(final QueueFiles files) {
        return new IllegalStateException("Invalid repair journal file of queue '" + files.queueName() + "': " +
                files.repairJournalFile());
    }

    /**
     * Returns the config of the journal mapping: the system defaults, with one expandable file whose max size holds
     * the slots before the headers and one header per index in the header files, rounded up to a power of two and at
     * least the region size, no overlap, as slots never cross a region, and a synchronous mapping strategy; on
     * hugetlbfs, regions are at least one huge page, and the file grows by regions
     */
    private static MappingConfig mappingConfig(final QueueFiles files, final QueueConfig queueConfig) {
        final MappingConfig defaults = MappingConfig.getDefault();
        final long hugePageSize = FileStores.hugePageSize(files.directory());
        final int regionSize = Math.toIntExact(Math.max(defaults.regionSize(), hugePageSize));
        final long minFileSize = hugePageSize == 0 ? defaults.minFileSize() : 0;
        final long length = Math.max(HEADERS_POSITION + headerFileBytes(files, queueConfig.rollHeaderFile()),
                Math.max(regionSize, minFileSize));
        return MappingConfig.configure()
                .regionSize(regionSize)
                .minFileSize(minFileSize)
                .maxFileSize(Long.highestOneBit(length - 1) << 1)
                .overlapSize(0)
                .expandFile(true)
                .rollFiles(false)
                .maxOpenFiles(1)
                .filesToCreateAhead(0)
                .mappingStrategy(MappingStrategyConfig.getDefaultSync())
                .lifecycleListener(queueConfig.lifecycleListener())
                .errorListener(queueConfig.errorListener())
                .toImmutableConfig();
    }

    /** Returns the total length of the header files, which holds an 8-byte header for every index found there */
    private static long headerFileBytes(final QueueFiles files, final boolean rollHeaderFile) {
        if (!rollHeaderFile) {
            return files.headerFile().length();
        }
        long bytes = 0;
        for (final File file : RollingFiles.listFiles(files.headerFile())) {
            bytes += file.length();
        }
        return bytes;
    }

    /**
     * Writes a journal, appending the headers in index order: closing it without committing deletes the journal file.
     */
    static final class Writer implements AutoCloseable {
        private final QueueFiles files;
        private final MappingConfig config;
        private final long startIndex;
        private final DynamicMutableMapping journal;
        private long headerCount;
        private boolean unmapped;
        private boolean committed;

        private Writer(final QueueFiles files, final MappingConfig config, final long startIndex) {
            this.files = requireNonNull(files);
            this.config = requireNonNull(config);
            this.startIndex = startIndex;
            this.journal = Mappings.dynamicMutableMapping(files.repairJournalFile(), OpenMode.OPEN_OR_CREATE,
                    config);
        }

        /**
         * Appends the header of the next index.
         *
         * @param header the header
         * @throws IllegalStateException if mapping fails
         */
        void add(final long header) {
            write(HEADERS_POSITION + headerCount * Long.BYTES, header);
            headerCount++;
        }

        long headerCount() {
            return headerCount;
        }

        /**
         * Completes the journal with the slots before the headers, and syncs it to disk, also its directory entry.
         *
         * @param oldEndIndex the end index of the queue before the repair
         * @return the journal
         * @throws IllegalStateException if mapping or syncing fails
         */
        RepairJournal commit(final long oldEndIndex) {
            write(START_INDEX_POSITION, startIndex);
            write(OLD_END_INDEX_POSITION, oldEndIndex);
            write(HEADER_COUNT_POSITION, headerCount);
            journal.sync(START_INDEX_POSITION);
            unmap();
            FileChannels.forceDirectory(files.directory());
            committed = true;
            return new RepairJournal(files, config, startIndex, oldEndIndex, headerCount);
        }

        private void write(final long position, final long value) {
            if (!journal.moveTo(position, Long.BYTES)) {
                throw new IllegalStateException("Moving to position " + position + " of repair journal file " +
                        files.repairJournalFile() + " failed");
            }
            journal.buffer().putLong(0, value);
        }

        private void unmap() {
            if (!unmapped) {
                unmapped = true;
                journal.close();
            }
        }

        @Override
        public void close() {
            unmap();
            if (!committed) {
                delete(files);
            }
        }
    }
}
