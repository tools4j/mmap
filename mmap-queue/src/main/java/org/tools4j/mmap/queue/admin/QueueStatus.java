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
package org.tools4j.mmap.queue.admin;

import org.tools4j.mmap.queue.api.Index;
import org.tools4j.mmap.queue.config.QueueLayoutConfig;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.UUID;

import static java.util.Objects.requireNonNull;

/**
 * The status of a queue, as {@link QueueAdmin#status()} reads it, for instance to decide how to repair it.
 *
 * @param layout            the layout of the queue
 * @param interruptedChange the change of the queue that was interrupted and is completed by the next operation of
 *                          {@link QueueAdmin} with exclusive access, {@link InterruptedChange#NONE NONE} if none
 * @param writerState       whether a writer is alive, with the queue open for writing
 * @param appenderIds       the appender IDs held, by open appenders or by appenders that ended without closing
 * @param syncStatus        the sync status, null if the queue does not sync, or a change was interrupted
 * @param endIndex          the index after the last entry with a header, {@link Index#NULL} if a change was
 *                          interrupted; moving on while a writer appends
 * @param findings          the findings of the entries after the durable index, null if they were not checked: if the
 *                          queue does not sync, a writer is alive, or a change was interrupted
 */
public record QueueStatus(QueueLayoutConfig layout,
                          InterruptedChange interruptedChange,
                          WriterState writerState,
                          int[] appenderIds,
                          SyncStatus syncStatus,
                          long endIndex,
                          Findings findings) {

    /**
     * Creates a queue status.
     *
     * @throws NullPointerException if the layout, interrupted change, writer state or appender IDs are null
     */
    public QueueStatus {
        requireNonNull(layout);
        requireNonNull(interruptedChange);
        requireNonNull(writerState);
        requireNonNull(appenderIds);
    }

    /** A change of the queue that was interrupted */
    public enum InterruptedChange {
        /** No change was interrupted */
        NONE,
        /** A compaction was interrupted after its copy was complete, see {@link QueueAdmin#compact()} */
        COMPACTION,
        /** A repair was interrupted after its journal was complete, see {@link QueueAdmin#repair(RepairStrategy)} */
        REPAIR
    }

    /** Whether a writer is alive, a queue instance having the queue open for writing */
    public enum WriterState {
        /** No writer is alive */
        NONE,
        /** A writer is alive */
        ALIVE,
        /** Unknown, as the lock files of the queue are not writable, for instance on a read-only file system */
        UNKNOWN
    }

    /**
     * The sync status of a queue that syncs: the terms, each writer session from the first writer opening the queue
     * to the last one closing it, see {@link org.tools4j.mmap.queue.config.RecoveryMode RecoveryMode}.
     *
     * @param term         the current term, started by the first writer that opened the queue last
     * @param closedTerm   the last term ended cleanly, with all entries durable
     * @param durableIndex the index up to which entries are on disk, not trusted for a copy
     * @param copy         true if the queue is a copy, whose entries are not known to be on disk
     * @param failed       true if a sync to disk failed: writers are refused until the queue is repaired
     * @param clean        true if the last term ended cleanly, so that the queue needs no recovery
     * @param bootId       the boot ID of the host that started the term, which changes with every boot; null if
     *                     unknown or no term was started
     * @param thisBoot     true if the term was started on this host since it booted, false if on another host,
     *                     before a reboot, or unknown
     */
    public record SyncStatus(long term, long closedTerm, long durableIndex, boolean copy, boolean failed,
                             boolean clean, UUID bootId, boolean thisBoot) {}

    /**
     * The findings of the entries after the durable index, all entries of a copy, as a repair finds them.
     *
     * @param fromIndex         the first index checked, the one after the durable index, the first index of a copy
     * @param endIndex          the index after the last entry with a header
     * @param counts            the number of entries per finding, leaving out findings of no entry, the gaps counted
     *                          per index
     * @param firstInvalidIndex the index of the first invalid entry, {@link Index#NULL} if all are valid
     * @param checksums         true if the queue has checksums
     */
    public record Findings(long fromIndex, long endIndex, Map<EntryFinding, Long> counts, long firstInvalidIndex,
                           boolean checksums) {

        /**
         * Creates findings, copying the counts.
         */
        public Findings {
            final Map<EntryFinding, Long> copy = new EnumMap<>(EntryFinding.class);
            copy.putAll(counts);
            counts = Collections.unmodifiableMap(copy);
        }

        /**
         * Returns the number of entries with the given finding.
         *
         * @param finding the finding
         * @return the number of entries, the gaps counted per index
         */
        public long count(final EntryFinding finding) {
            return counts.getOrDefault(finding, 0L);
        }

        /**
         * Returns the number of invalid entries, all but the {@linkplain EntryFinding#UNCHECKED unchecked} ones.
         *
         * @return the number of invalid entries, the gaps counted per index
         */
        public long invalid() {
            return counts.entrySet().stream()
                    .filter(entry -> entry.getKey() != EntryFinding.UNCHECKED)
                    .mapToLong(Map.Entry::getValue)
                    .sum();
        }

        /**
         * Returns how many entries a repair with the given strategy would remove, gaps included.
         *
         * @param strategy the repair strategy
         * @return the number of entries removed, or -1 if the strategy cannot repair the queue:
         *         {@link RepairStrategy#REMOVE_INVALID REMOVE_INVALID} without checksums
         */
        public long removedBy(final RepairStrategy strategy) {
            return switch (strategy) {
                case TRUNCATE_AT_FIRST_INVALID -> firstInvalidIndex == Index.NULL ? 0 : endIndex - firstInvalidIndex;
                case REMOVE_INVALID -> checksums ? invalid() : -1;
                case TRUNCATE_TO_DURABLE -> endIndex - fromIndex;
            };
        }
    }
}
