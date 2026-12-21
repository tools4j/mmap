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
import org.tools4j.mmap.core.unsafe.UnsafeAccess;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.DynamicMapping;
import org.tools4j.mmap.mapping.api.DynamicMutableMapping;
import org.tools4j.mmap.mapping.api.Mappings;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.mapping.config.MappingConfig;
import org.tools4j.mmap.mapping.config.MappingStrategyConfig;
import org.tools4j.mmap.queue.api.EntryFinding;
import org.tools4j.mmap.queue.api.Index;
import org.tools4j.mmap.queue.api.RepairDecider;
import org.tools4j.mmap.queue.api.RepairDecision;
import org.tools4j.mmap.queue.api.RepairStrategy;
import org.tools4j.mmap.queue.config.ChecksumMode;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.SyncMode;
import org.tools4j.mmap.queue.impl.RecoveryScan.ScanControl;

import java.util.Arrays;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.queue.impl.Headers.HEADER_LENGTH;
import static org.tools4j.mmap.queue.impl.QueueMappingConfigs.headerMappingConfig;
import static org.tools4j.mmap.queue.impl.QueueMappingConfigs.payloadMappingConfig;

/**
 * The repair of a queue through the admin, see docs/crash-recovery.md, while the open lock and the
 * {@linkplain QueueWriterLock writer lock} are held exclusively, so that no writer is alive.
 * <ol>
 *     <li>Decide: scans the entries after the trusted durable index, all entries of a copy or of a queue that does
 *     not sync, as the first writer recovering the queue does, and decides for each what to do, as defined by the
 *     strategy or asked from a decider, changing nothing.</li>
 *     <li>Remove: truncating clears the headers from the last one downwards, consistent if interrupted. Moving entries
 *     down, to remove single entries, or storing their checksums anew is written ahead to a {@link RepairJournal},
 *     then the repairing flag of the meta file is set, the commit point, so that the queue cannot be opened until
 *     the journal is applied, by this repair or by the next operation with exclusive access.</li>
 *     <li>Finish, if the queue syncs: after a failed sync, writes the entries kept after the durable index once more,
 *     as the operating system may consider them written although they are not on disk; syncs them, sets the durable
 *     index to the last entry kept, clears the failed flag, and starts and ends a term, so that the queue is clean
 *     and readers waiting for its recovery read it.</li>
 * </ol>
 * Allocates mappings, the decisions and messages, once per repair, not on a hot path; the headers of a journal are
 * written to its file, not kept in memory.
 */
enum QueueRepair {
    ;

    /**
     * Repairs the queue as defined by the strategy.
     *
     * @param files          the queue files
     * @param config         the queue config with the layout of the queue applied
     * @param strategy       the repair strategy
     * @param markRepairing  sets the repairing flag of the meta file, the commit point of moving entries
     * @param clearRepairing clears the repairing flag of the meta file
     * @return the number of entries removed, gaps included
     * @throws IllegalStateException if truncating to the durable index a queue that does not sync, which has no
     *                               durable index, removing the invalid entries of a queue without checksums, or if
     *                               mapping or syncing fails
     */
    static long repair(final QueueFiles files,
                       final QueueConfig config,
                       final RepairStrategy strategy,
                       final Runnable markRepairing,
                       final Runnable clearRepairing) {
        if (strategy == RepairStrategy.TRUNCATE_TO_DURABLE && config.syncMode() != SyncMode.ON) {
            throw new IllegalStateException("Queue " + files.queueName() + " cannot be truncated to its durable " +
                    "index, as it does not sync");
        }
        if (strategy == RepairStrategy.REMOVE_INVALID && config.checksumMode() != ChecksumMode.ON) {
            throw new IllegalStateException("The invalid entries of queue " + files.queueName() + " cannot be " +
                    "removed, as without checksums, a torn payload with a valid length cannot be detected: decide " +
                    "for each entry with QueueAdmin.repair(RepairDecider)");
        }
        return repairQueue(files, config, strategyDecider(strategy), markRepairing, clearRepairing);
    }

    /**
     * Repairs the queue as the decider decides for each entry that is invalid or, in a queue that syncs without
     * checksums, follows the durable index, which cannot be checked.
     *
     * @param files          the queue files
     * @param config         the queue config with the layout of the queue applied
     * @param decider        the decider
     * @param markRepairing  sets the repairing flag of the meta file, the commit point of moving entries
     * @param clearRepairing clears the repairing flag of the meta file
     * @return the number of entries removed, gaps included, 0 if the decider aborts
     * @throws IllegalArgumentException if the decider keeps an entry that is not keepable
     * @throws IllegalStateException    if mapping or syncing fails
     */
    static long repair(final QueueFiles files,
                       final QueueConfig config,
                       final RepairDecider decider,
                       final Runnable markRepairing,
                       final Runnable clearRepairing) {
        requireNonNull(decider);
        return repairQueue(files, config,
                (index, finding, entry) -> finding == null ? RepairDecision.KEEP :
                        decider.decide(index, finding, entry),
                markRepairing, clearRepairing);
    }

    /**
     * Completes a repair that was interrupted after its repairing flag was set, from its journal.
     *
     * @param files          the queue files
     * @param config         the queue config with the layout of the queue applied
     * @param clearRepairing clears the repairing flag of the meta file
     * @throws IllegalStateException if the journal is missing or invalid, or if mapping or syncing fails
     */
    static void complete(final QueueFiles files, final QueueConfig config, final Runnable clearRepairing) {
        complete(files, config, RepairJournal.read(files, config), clearRepairing);
    }

    /**
     * Returns the decider of the strategy, deciding also for valid entries, passed with a null finding, for
     * {@link RepairStrategy#TRUNCATE_TO_DURABLE}, which removes all entries scanned
     */
    private static RepairDecider strategyDecider(final RepairStrategy strategy) {
        return switch (strategy) {
            case TRUNCATE_AT_FIRST_INVALID -> (index, finding, entry) ->
                    finding == null || finding == EntryFinding.UNCHECKED ? RepairDecision.KEEP :
                            RepairDecision.TRUNCATE;
            case REMOVE_INVALID -> (index, finding, entry) ->
                    finding == null ? RepairDecision.KEEP : RepairDecision.REMOVE;
            case TRUNCATE_TO_DURABLE -> (index, finding, entry) -> RepairDecision.TRUNCATE;
        };
    }

    /** Repairs the queue as the decider decides for every entry scanned, valid ones passed with a null finding */
    private static long repairQueue(final QueueFiles files,
                                    final QueueConfig config,
                                    final RepairDecider decider,
                                    final Runnable markRepairing,
                                    final Runnable clearRepairing) {
        final long fromIndex = fromIndex(files, config);
        if (fromIndex == Index.NULL) {
            return 0;
        }
        final long oldEndIndex;
        final long newEndIndex;
        final RepairJournal journal;
        try (final Decisions decisions = new Decisions(files, config, decider)) {
            oldEndIndex = RecoveryScan.scan(files, config, fromIndex, decisions::onIndex).endIndex();
            if (decisions.aborted) {
                return 0;
            }
            newEndIndex = decisions.newEndIndex(oldEndIndex);
            journal = decisions.commitJournal(oldEndIndex);
        }
        if (journal == null) {
            if (newEndIndex < oldEndIndex) {
                try (final RepairMappings mappings = new RepairMappings(files, config)) {
                    Headers.clearHeaders(mappings.header, newEndIndex, oldEndIndex - 1, files.queueName());
                }
            }
            finish(files, config, newEndIndex - 1);
        } else {
            markRepairing.run();
            complete(files, config, journal, clearRepairing);
        }
        return oldEndIndex - newEndIndex;
    }

    /**
     * Returns the index to scan from: the one after the trusted durable index if the queue syncs, or
     * {@link Index#NULL} if it is clean and its sync did not fail, so that there is nothing to repair; the first
     * index if it does not sync
     */
    private static long fromIndex(final QueueFiles files, final QueueConfig config) {
        if (config.syncMode() != SyncMode.ON) {
            return Index.FIRST;
        }
        try (final QueueSyncFile syncFile = QueueSyncFile.open(files.syncFile(), AccessMode.READ_ONLY,
                config.lifecycleListener(), config.errorListener())) {
            final long fileId = syncFile.idOfFile();
            return !syncFile.failed() && syncFile.clean(fileId) ? Index.NULL :
                    QueueRecovery.trustedDurableIndex(syncFile, fileId) + 1;
        }
    }

    /** Applies the journal, finishes the repair, clears the repairing flag and deletes the journal file */
    private static void complete(final QueueFiles files,
                                 final QueueConfig config,
                                 final RepairJournal journal,
                                 final Runnable clearRepairing) {
        apply(files, config, journal);
        finish(files, config, journal.newEndIndex() - 1);
        clearRepairing.run();
        RepairJournal.delete(files);
    }

    /**
     * Writes the headers of the journal, after storing the checksums of their entries for their new indices if the
     * queue has checksums, then clears the headers after them up to the old end, from the last one downwards
     */
    private static void apply(final QueueFiles files, final QueueConfig config, final RepairJournal journal) {
        final boolean checksums = config.checksumMode() == ChecksumMode.ON;
        final MutableMemoryBuffer indexBuffer = MemoryBuffers.allocateDirect(Long.BYTES);
        try (final RepairMappings mappings = new RepairMappings(files, config)) {
            journal.forEachHeader((index, header) -> {
                if (checksums) {
                    final MutableMemoryBuffer payload = mappings.payload(header, index);
                    final int length = payload.getInt(EntryHeaderFlyweight.OFFSET_LENGTH);
                    payload.putInt(EntryHeaderFlyweight.OFFSET_CHECKSUM, EntryHeaderFlyweight.checksum(
                            EntryHeaderFlyweight.dataChecksum(payload, length), index, indexBuffer, 0));
                }
                mappings.header(index).putLongRelease(0, header);
            });
            if (journal.newEndIndex() < journal.oldEndIndex()) {
                Headers.clearHeaders(mappings.header, journal.newEndIndex(), journal.oldEndIndex() - 1,
                        files.queueName());
            }
        }
    }

    /**
     * Finishes the repair of a queue that syncs: after a failed sync, writes the entries kept after the trusted
     * durable index once more, then syncs them, sets the durable index to the last entry kept, clears the failed flag
     * and starts a term and ends it at once, synced, so that the queue is clean; each step repeatable
     */
    private static void finish(final QueueFiles files, final QueueConfig config, final long lastKept) {
        if (config.syncMode() != SyncMode.ON) {
            return;
        }
        try (final QueueSyncFile syncFile = QueueSyncFile.open(files.syncFile(), AccessMode.READ_WRITE,
                config.lifecycleListener(), config.errorListener())) {
            final long fileId = syncFile.idOfFile();
            final long durableIndex = QueueRecovery.trustedDurableIndex(syncFile, fileId);
            if (lastKept > durableIndex) {
                if (syncFile.failed()) {
                    rewriteEntries(files, config, durableIndex + 1, lastKept);
                }
                files.syncFiles();
            }
            syncFile.lowerDurableIndex(lastKept);
            syncFile.persist(lastKept);
            syncFile.clearFailed();
            syncFile.closeTerm(syncFile.startTerm(fileId));
            syncFile.sync();
            syncFile.publish(lastKept);
        }
    }

    /**
     * Writes the entries from the first to the last index once more, after a failed sync, and syncs them through
     * their mappings: one atomic write of the value it holds per page of each entry and of its header, which marks
     * the page dirty, as the operating system may have marked it clean after the failed sync without writing it to
     * disk. Atomic, so that the compiler cannot drop the write as redundant; harmless to readers, as each value stays
     * the same.
     */
    private static void rewriteEntries(final QueueFiles files,
                                       final QueueConfig config,
                                       final long firstIndex,
                                       final long lastIndex) {
        final long pageMask = UnsafeAccess.pageSize() - 1;
        final long[] payloadStart = new long[Headers.MAX_APPENDERS];
        final long[] payloadEnd = new long[Headers.MAX_APPENDERS];
        Arrays.fill(payloadStart, Long.MAX_VALUE);
        try (final RepairMappings mappings = new RepairMappings(files, config)) {
            for (long index = firstIndex; index <= lastIndex; index++) {
                final long hdr = mappings.header(index).getAndAddLong(0, 0);
                final MutableMemoryBuffer payload = mappings.payload(hdr, index);
                final long position = Headers.payloadPosition(hdr);
                final long end = position + HEADER_LENGTH + payload.getInt(EntryHeaderFlyweight.OFFSET_LENGTH);
                for (long page = position; page < end; page = (page | pageMask) + 1) {
                    payload.getAndAddLong((int) (page - position), 0);
                }
                final int appenderId = Headers.appenderId(hdr);
                payloadStart[appenderId] = Math.min(payloadStart[appenderId], position);
                payloadEnd[appenderId] = Math.max(payloadEnd[appenderId], end);
            }
            final long headerStart = headerBlockStart(firstIndex);
            mappings.header.sync(headerStart, headerBlockStart(lastIndex) + Headers.BIJECTION_BLOCK_SIZE * HEADER_LENGTH
                    - headerStart);
            for (int appenderId = 0; appenderId < Headers.MAX_APPENDERS; appenderId++) {
                if (payloadStart[appenderId] < payloadEnd[appenderId]) {
                    mappings.payloadMapping(appenderId).sync(payloadStart[appenderId],
                            payloadEnd[appenderId] - payloadStart[appenderId]);
                }
            }
        }
    }

    /** Returns the position of the block of headers holding the header of the index, as the bijection permutes them */
    private static long headerBlockStart(final long index) {
        return (index & -Headers.BIJECTION_BLOCK_SIZE) * HEADER_LENGTH;
    }

    /**
     * The decisions of a repair, made while scanning: from the first entry removed or keeping a failed checksum on,
     * the headers of the entries kept are written to the journal, and where the queue is truncated, if it is, after
     * which the scan only finds the end; closing deletes a journal not committed
     */
    private static final class Decisions implements AutoCloseable {
        private final QueueFiles files;
        private final QueueConfig config;
        private final RepairDecider decider;
        private final boolean unchecked;
        private final boolean checksums;
        private final EntryFlyweight entry = new EntryFlyweight();
        private RepairJournal.Writer journal;
        private long removed;
        long truncateIndex = Index.NULL;
        boolean aborted;

        Decisions(final QueueFiles files, final QueueConfig config, final RepairDecider decider) {
            this.files = requireNonNull(files);
            this.config = requireNonNull(config);
            this.decider = requireNonNull(decider);
            this.checksums = config.checksumMode() == ChecksumMode.ON;
            this.unchecked = config.syncMode() == SyncMode.ON && !checksums;
        }

        ScanControl onIndex(final long index, final long header, final EntryFinding defect,
                            final MemoryBuffer payload) {
            final EntryFinding finding = defect == null && unchecked ? EntryFinding.UNCHECKED : defect;
            return switch (decide(index, finding, payload)) {
                case KEEP -> {
                    keep(index, header, finding);
                    yield ScanControl.CHECK;
                }
                case REMOVE -> {
                    remove(index);
                    yield ScanControl.CHECK;
                }
                case TRUNCATE -> {
                    truncateIndex = index;
                    yield ScanControl.FIND_END;
                }
                case ABORT -> {
                    aborted = true;
                    yield ScanControl.ABORT;
                }
            };
        }

        private RepairDecision decide(final long index, final EntryFinding finding, final MemoryBuffer payload) {
            if (payload == null) {
                return decider.decide(index, finding, null);
            }
            entry.wrap(payload, index, checksums);
            try {
                return decider.decide(index, finding, entry);
            } finally {
                entry.unwrap();
            }
        }

        private void remove(final long index) {
            if (journal == null) {
                journal = RepairJournal.create(files, config, index);
            }
            removed++;
        }

        private void keep(final long index, final long header, final EntryFinding finding) {
            if (finding != null && !finding.keepable()) {
                throw new IllegalArgumentException("Entry " + index + " of queue " + files.queueName() + " cannot " +
                        "be kept, as it has no data: " + finding);
            }
            if (journal == null && finding == EntryFinding.CHECKSUM) {
                journal = RepairJournal.create(files, config, index);
            }
            if (journal != null) {
                journal.add(header);
            }
        }

        /** Returns the end index after the repair, given the end index before */
        long newEndIndex(final long oldEndIndex) {
            return (truncateIndex != Index.NULL ? truncateIndex : oldEndIndex) - removed;
        }

        /**
         * Commits and returns the journal if it holds headers, or returns null if no headers are to be written, as the
         * repair only truncates the queue, if anything
         */
        RepairJournal commitJournal(final long oldEndIndex) {
            return journal == null || journal.headerCount() == 0 ? null : journal.commit(oldEndIndex);
        }

        @Override
        public void close() {
            if (journal != null) {
                journal.close();
            }
        }
    }

    /** The mappings of a repair writing entries: the header mapping and the payload mappings, created on demand */
    private static final class RepairMappings implements AutoCloseable {
        private final QueueFiles files;
        private final MappingConfig payloadConfig;
        private final DynamicMutableMapping[] payloads = new DynamicMutableMapping[Headers.MAX_APPENDERS];
        final DynamicMutableMapping header;

        RepairMappings(final QueueFiles files, final QueueConfig config) {
            this.files = requireNonNull(files);
            this.payloadConfig = payloadMappingConfig(config, MappingStrategyConfig.getDefaultSync(),
                    config.appenderConfig().maxOpenPayloadFiles(), 0, false);
            this.header = Mappings.dynamicMutableMapping(files.headerFile(), OpenMode.OPEN_OR_CREATE,
                    headerMappingConfig(config, MappingStrategyConfig.getDefaultSync(),
                            config.appenderConfig().maxOpenHeaderFiles(), 0, false));
        }

        /** Returns the header buffer of the index */
        MutableMemoryBuffer header(final long index) {
            if (!Headers.moveToHeaderIndex(header, index)) {
                throw new IllegalStateException("Moving to header of entry " + index + " failed for queue " +
                        files.queueName());
            }
            return header.buffer();
        }

        /** Returns the payload buffer at the start of the entry with the given header and index */
        MutableMemoryBuffer payload(final long hdr, final long index) {
            final DynamicMutableMapping mapping = payloadMapping(Headers.appenderId(hdr));
            if (!mapping.moveTo(Headers.payloadPosition(hdr), DynamicMapping.STRETCH_LENGTH)) {
                throw new IllegalStateException("Moving to payload position " + Headers.payloadPosition(hdr) +
                        " of entry " + index + " failed for queue " + files.queueName());
            }
            return mapping.buffer();
        }

        DynamicMutableMapping payloadMapping(final int appenderId) {
            DynamicMutableMapping mapping = payloads[appenderId];
            if (mapping == null) {
                mapping = Mappings.dynamicMutableMapping(files.payloadFile(appenderId), OpenMode.READ_WRITE,
                        payloadConfig);
                payloads[appenderId] = mapping;
            }
            return mapping;
        }

        @Override
        public void close() {
            for (final DynamicMutableMapping mapping : payloads) {
                if (mapping != null) {
                    mapping.close();
                }
            }
            header.close();
        }
    }
}
