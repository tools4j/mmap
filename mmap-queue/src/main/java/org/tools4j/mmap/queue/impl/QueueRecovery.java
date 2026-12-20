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

import org.tools4j.mmap.core.base.Describable;
import org.tools4j.mmap.core.base.ErrorListener;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.DynamicMapping;
import org.tools4j.mmap.mapping.api.DynamicMutableMapping;
import org.tools4j.mmap.mapping.api.Mappings;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.mapping.config.MappingConfig;
import org.tools4j.mmap.mapping.config.MappingStrategyConfig;
import org.tools4j.mmap.queue.api.Index;
import org.tools4j.mmap.queue.api.RecoveryRequiredException;
import org.tools4j.mmap.queue.config.ChecksumMode;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.RecoveryMode;
import org.tools4j.mmap.queue.config.SyncMode;

import java.util.Arrays;

import static org.tools4j.mmap.queue.impl.Headers.NULL_HEADER;
import static org.tools4j.mmap.queue.impl.QueueMappingConfigs.headerMappingConfig;

/**
 * What the first writer to open a queue and the last writer to close it do, while holding the open lock and the
 * {@linkplain QueueWriterLock writer lock} exclusively, see docs/crash-recovery.md. The first writer releases all
 * appender IDs, as no appender is running, and, if the queue syncs, recovers it unless it is clean, then starts a new
 * term; the last writer ends the term cleanly if all entries are durable. A queue whose sync failed is left as it is,
 * until it is repaired.
 * <p>
 * Allocates mappings, the ID pool and messages, once per first or last writer, not on a hot path.
 */
enum QueueRecovery {
    ;

    /**
     * Prepares the queue for the first writer: releases all appender IDs, and, if the queue syncs and is not clean,
     * recovers it as defined by the recovery mode, then starts a new term, synced to disk before any entry is
     * appended. Removed entries and released IDs are reported as a warning.
     *
     * @param files         the queue files
     * @param config        the queue config with the layout of the queue applied
     * @param source        the queue, the source of warnings
     * @param errorListener the listener warned of removed entries and released IDs
     * @return the index of the last entry kept after the durable index, to be synced, or {@link Index#NULL} if none
     * @throws RecoveryRequiredException if recovering in {@link RecoveryMode#MANUAL MANUAL} mode would remove entries
     * @throws IllegalStateException     if mapping fails
     */
    static long openFirstWriter(final QueueFiles files,
                                final QueueConfig config,
                                final Describable source,
                                final ErrorListener errorListener) {
        releaseAppenderIds(files, config, source, errorListener);
        if (config.syncMode() != SyncMode.ON) {
            return Index.NULL;
        }
        try (final QueueSyncFile syncFile = QueueSyncFile.open(files.syncFile(), AccessMode.READ_WRITE,
                config.lifecycleListener(), errorListener)) {
            if (syncFile.failed()) {
                return Index.NULL;
            }
            final long fileId = syncFile.idOfFile();
            final long lastToSync = syncFile.clean(fileId) ? Index.NULL :
                    recover(files, config, syncFile, fileId, source, errorListener);
            syncFile.startTerm(fileId);
            syncFile.sync();
            return lastToSync;
        }
    }

    /**
     * Ends the term of the last writer cleanly if the queue syncs, no sync failed, and all entries are durable, so
     * that the next writer to open finds the queue clean.
     *
     * @param files         the queue files
     * @param config        the queue config with the layout of the queue applied
     * @param errorListener the listener of the mappings
     * @throws IllegalStateException if mapping fails
     */
    static void closeLastWriter(final QueueFiles files, final QueueConfig config, final ErrorListener errorListener) {
        if (config.syncMode() != SyncMode.ON) {
            return;
        }
        try (final QueueSyncFile syncFile = QueueSyncFile.open(files.syncFile(), AccessMode.READ_WRITE,
                config.lifecycleListener(), errorListener)) {
            if (!syncFile.failed() && !hasEntry(files, config, syncFile.visibleIndex() + 1)) {
                syncFile.closeTerm(syncFile.term());
                syncFile.sync();
            }
        }
    }

    private static void releaseAppenderIds(final QueueFiles files,
                                           final QueueConfig config,
                                           final Describable source,
                                           final ErrorListener errorListener) {
        if (!files.idPoolFile().isFile()) {
            return;
        }
        final int[] released;
        try (final AppenderIdPool idPool = new AppenderIdPool(files.idPoolFile(), AppenderIdPool.MAX_IDS,
                config.lifecycleListener(), errorListener)) {
            released = idPool.releaseAll();
        }
        if (released.length > 0) {
            errorListener.onWarning(source, "Released appender IDs " + Arrays.toString(released) + " of queue " +
                    files.queueName() + ", held by writers that ended without closing");
        }
    }

    /**
     * Recovers the queue that is not clean as defined by the recovery mode: scans the entries from the one after the
     * durable index, or from the first one for a copy of the queue, whose durable index is not trusted, then removes
     * entries from the first one not kept, and lowers the durable index if it lies beyond the entries kept; returns
     * the last entry kept after the durable index.
     */
    private static long recover(final QueueFiles files,
                                final QueueConfig config,
                                final QueueSyncFile syncFile,
                                final long fileId,
                                final Describable source,
                                final ErrorListener errorListener) {
        final boolean copy = syncFile.fileId() != fileId;
        final long durableIndex = syncFile.persistedIndex();
        final RecoveryScan.Result scan = RecoveryScan.scan(files, config, copy ? Index.FIRST : durableIndex + 1,
                (index, defect) -> {});
        final long keptEnd = keptEnd(config, scan, durableIndex, files.queueName());
        if (keptEnd < scan.endIndex()) {
            removeEntries(files, config, keptEnd, scan.endIndex() - 1);
            errorListener.onWarning(source, "Recovered queue " + files.queueName() + (copy ? ", a copy," : "") +
                    " by removing the " + (scan.endIndex() - keptEnd) + " entries from index " + keptEnd + ", " +
                    scan.defects() + " of them invalid, with durable index " + durableIndex + " and recovery mode " +
                    config.durabilityConfig().recoveryMode());
        }
        if (keptEnd - 1 < durableIndex) {
            syncFile.lowerDurableIndex(keptEnd - 1);
        }
        return keptEnd - 1 > durableIndex ? keptEnd - 1 : Index.NULL;
    }

    /** Returns the index of the first entry not kept as defined by the recovery mode, the end index if all are kept */
    private static long keptEnd(final QueueConfig config,
                                final RecoveryScan.Result scan,
                                final long durableIndex,
                                final String queueName) {
        final long validEnd = scan.firstDefectIndex() == Index.NULL ? scan.endIndex() : scan.firstDefectIndex();
        final RecoveryMode mode = config.durabilityConfig().recoveryMode();
        if (mode == RecoveryMode.AUTO_TRUNCATE_AT_FIRST_INVALID) {
            return validEnd;
        }
        if (mode == RecoveryMode.AUTO_TRUNCATE_TO_DURABLE) {
            return Math.min(validEnd, durableIndex + 1);
        }
        final boolean unchecked = config.checksumMode() != ChecksumMode.ON && scan.endIndex() > durableIndex + 1;
        if (scan.defects() > 0 || unchecked) {
            throw new RecoveryRequiredException("Queue " + queueName + " requires recovery: " +
                    (scan.defects() > 0 ? scan.defects() + " invalid entries, the first at index " +
                            scan.firstDefectIndex() : (scan.endIndex() - durableIndex - 1) +
                            " entries after the durable index, which cannot be checked without checksums") +
                    ", with durable index " + durableIndex + " and end index " + scan.endIndex() + "; inspect and " +
                    "repair it through QueueAdmin", durableIndex, scan.endIndex(), scan.defects(),
                    scan.firstDefectIndex());
        }
        return scan.endIndex();
    }

    /** Removes the entries by clearing their headers from the last one down, syncing them */
    private static void removeEntries(final QueueFiles files,
                                      final QueueConfig config,
                                      final long firstIndex,
                                      final long lastIndex) {
        try (final DynamicMutableMapping header = Mappings.dynamicMutableMapping(files.headerFile(),
                OpenMode.OPEN_OR_CREATE, headerConfig(config))) {
            Headers.clearHeaders(header, firstIndex, lastIndex, files.queueName());
        }
    }

    private static boolean hasEntry(final QueueFiles files, final QueueConfig config, final long index) {
        try (final DynamicMapping header = Mappings.dynamicMapping(files.headerFile(), OpenMode.READ_ONLY_LAZY,
                headerConfig(config))) {
            return Headers.probeHeader(header, index) != NULL_HEADER;
        }
    }

    /** Returns the config of a header mapping with a synchronous mapping strategy */
    private static MappingConfig headerConfig(final QueueConfig config) {
        return headerMappingConfig(config, MappingStrategyConfig.getDefaultSync(),
                config.appenderConfig().maxOpenHeaderFiles(), 0, false);
    }
}
