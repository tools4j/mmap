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

import org.tools4j.mmap.core.concurrent.AtomicIdBitSet;
import org.tools4j.mmap.core.internal.BootIds;
import org.tools4j.mmap.core.internal.FileIdentity;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.DynamicMapping;
import org.tools4j.mmap.mapping.api.Mappings;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.mapping.config.MappingStrategyConfig;
import org.tools4j.mmap.queue.admin.EntryFinding;
import org.tools4j.mmap.queue.admin.EntryInspector;
import org.tools4j.mmap.queue.admin.QueueStatus;
import org.tools4j.mmap.queue.admin.QueueStatus.Findings;
import org.tools4j.mmap.queue.admin.QueueStatus.InterruptedChange;
import org.tools4j.mmap.queue.admin.QueueStatus.SyncStatus;
import org.tools4j.mmap.queue.admin.QueueStatus.WriterState;
import org.tools4j.mmap.queue.api.Index;
import org.tools4j.mmap.queue.config.ChecksumMode;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.QueueLayoutConfig;
import org.tools4j.mmap.queue.config.SyncMode;
import org.tools4j.mmap.queue.impl.RecoveryScan.ScanControl;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.util.EnumMap;
import java.util.Map;
import java.util.UUID;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.queue.impl.Headers.NULL_HEADER;
import static org.tools4j.mmap.queue.impl.QueueMappingConfigs.headerMappingConfig;

/**
 * The read-only inspection of a queue through the admin: its {@linkplain QueueStatus status}, and its entries one by
 * one, read from the queue files without opening the queue, so that also a queue that cannot be opened is inspected,
 * for instance as it requires recovery.
 * <p>
 * Allocates the status, mappings and the counts, once per call, not on a hot path.
 */
enum QueueInspection {
    ;

    /**
     * Returns the status of the queue, holding its open lock shared meanwhile.
     *
     * @param files    the queue files
     * @param defaults the queue config to apply the layout of the queue to
     * @return the status
     * @throws IllegalArgumentException if the queue does not exist
     * @throws IllegalStateException    if the open lock cannot be taken in time, or reading fails
     */
    static QueueStatus status(final QueueFiles files, final QueueConfig defaults) {
        try (final QueueOpenLock ignored = QueueOpenLock.lockShared(files.openLockFile());
             final RandomAccessFile metaFile = new RandomAccessFile(files.metaFile(), "r")) {
            final FileChannel channel = metaFile.getChannel();
            final QueueMetaFormat format = QueueMetaFile.read(files.metaFile(), channel, true);
            if (format == null) {
                throw new IllegalArgumentException("Queue does not exist: " + files.directory().getAbsolutePath());
            }
            final QueueLayoutConfig layout = format.layout();
            final InterruptedChange interruptedChange = format.isSet(QueueMetaFlag.COMPACTING) ?
                    InterruptedChange.COMPACTION : format.isSet(QueueMetaFlag.REPAIRING) ? InterruptedChange.REPAIR :
                    InterruptedChange.NONE;
            final WriterState writerState = QueueRecovery.writerState(files);
            final int[] appenderIds = AtomicIdBitSet.acquiredIds(format.appenderIds(), Headers.MAX_APPENDERS);
            if (interruptedChange != InterruptedChange.NONE) {
                return new QueueStatus(layout, interruptedChange, writerState, appenderIds, null, Index.NULL, null);
            }
            final QueueConfig config = QueueLayoutConfigs.applyLayout(defaults, layout);
            if (config.syncMode() != SyncMode.ON) {
                return new QueueStatus(layout, interruptedChange, writerState, appenderIds, null,
                        endIndex(files, config, Index.FIRST), null);
            }
            try (final QueueSyncFile syncFile = QueueSyncFile.open(files.syncFile(), AccessMode.READ_ONLY,
                    config.lifecycleListener(), config.errorListener())) {
                final FileIdentity identity = syncFile.identityOfFile();
                final UUID bootId = syncFile.bootId();
                final SyncStatus syncStatus = new SyncStatus(syncFile.term(), syncFile.closedTerm(),
                        syncFile.persistedIndex(), !syncFile.identifies(identity), syncFile.failed(),
                        syncFile.clean(identity), bootId, bootId != null && bootId.equals(BootIds.current()));
                final long fromIndex = QueueRecovery.trustedDurableIndex(syncFile, identity) + 1;
                final boolean checksums = config.checksumMode() == ChecksumMode.ON;
                if (writerState == WriterState.ALIVE) {
                    return new QueueStatus(layout, interruptedChange, writerState, appenderIds, syncStatus,
                            endIndex(files, config, fromIndex), null);
                }
                final Findings findings = syncStatus.clean() && !syncStatus.failed() ?
                        new Findings(fromIndex, endIndex(files, config, fromIndex), Map.of(), Index.NULL, checksums) :
                        findings(files, config, fromIndex, checksums);
                return new QueueStatus(layout, interruptedChange, writerState, appenderIds, syncStatus,
                        findings.endIndex(), findings);
            }
        } catch (final IOException e) {
            throw new IllegalStateException("Reading queue meta file " + files.metaFile() + " failed: " + e, e);
        }
    }

    /**
     * Returns the number of entries of the queue, the index after the last one with a header, found by a binary
     * search of the headers, as readers would wait for a queue that requires recovery.
     *
     * @param files    the queue files
     * @param defaults the queue config to apply the layout of the queue to
     * @return the number of entries
     * @throws IllegalArgumentException if the queue does not exist
     * @throws IllegalStateException    if a change of the queue was interrupted, or mapping fails
     */
    static long size(final QueueFiles files, final QueueConfig defaults) {
        final QueueLayoutConfig layout = QueueMetaFile.readLayout(files);
        if (layout == null) {
            throw new IllegalArgumentException("Queue does not exist: " + files.directory().getAbsolutePath());
        }
        final QueueConfig config = QueueLayoutConfigs.applyLayout(defaults, layout);
        try (final DynamicMapping header = Mappings.dynamicMapping(files.headerFile(), OpenMode.READ_ONLY_LAZY,
                headerMappingConfig(config, MappingStrategyConfig.getDefaultSync(),
                        config.pollerConfig().maxOpenHeaderFiles(), 0, false))) {
            return Headers.binarySearchLastIndex(header, Index.FIRST) + 1;
        }
    }

    /**
     * Passes the entries from the given index on to the inspector, until it returns false.
     *
     * @param files     the queue files
     * @param defaults  the queue config to apply the layout of the queue to
     * @param fromIndex the index to start at
     * @param inspector the inspector
     * @return the index after the last entry with a header, or after the one at which the inspector returned false
     * @throws IllegalArgumentException if the queue does not exist, or the index is negative
     * @throws IllegalStateException    if a change of the queue was interrupted, or reading fails
     */
    static long inspect(final QueueFiles files,
                        final QueueConfig defaults,
                        final long fromIndex,
                        final EntryInspector inspector) {
        requireNonNull(inspector);
        if (fromIndex < 0) {
            throw new IllegalArgumentException("Invalid index " + fromIndex + ", must not be negative");
        }
        final QueueLayoutConfig layout = QueueMetaFile.readLayout(files);
        if (layout == null) {
            throw new IllegalArgumentException("Queue does not exist: " + files.directory().getAbsolutePath());
        }
        final QueueConfig config = QueueLayoutConfigs.applyLayout(defaults, layout);
        final long uncheckedFrom = uncheckedFrom(files, config);
        return RecoveryScan.scan(files, config, fromIndex, (index, header, defect, entry) -> {
            final EntryFinding finding = defect == null && index >= uncheckedFrom ? EntryFinding.UNCHECKED : defect;
            final boolean gap = header == NULL_HEADER;
            return inspector.inspect(index, gap ? -1 : Headers.appenderId(header),
                    gap ? -1 : Headers.payloadPosition(header), finding, entry) ? ScanControl.CHECK : ScanControl.ABORT;
        }).endIndex();
    }

    /**
     * Returns the first index whose entries cannot be checked: the one after the trusted durable index of a queue that
     * syncs without checksums, none otherwise
     */
    private static long uncheckedFrom(final QueueFiles files, final QueueConfig config) {
        if (config.syncMode() != SyncMode.ON || config.checksumMode() == ChecksumMode.ON) {
            return Long.MAX_VALUE;
        }
        try (final QueueSyncFile syncFile = QueueSyncFile.open(files.syncFile(), AccessMode.READ_ONLY,
                config.lifecycleListener(), config.errorListener())) {
            return QueueRecovery.trustedDurableIndex(syncFile, syncFile.identityOfFile()) + 1;
        }
    }

    /** Scans the entries from the given index on as a repair does, and returns the findings */
    private static Findings findings(final QueueFiles files,
                                     final QueueConfig config,
                                     final long fromIndex,
                                     final boolean checksums) {
        final Map<EntryFinding, Long> counts = new EnumMap<>(EntryFinding.class);
        final RecoveryScan.Result scan = RecoveryScan.scan(files, config, fromIndex, (index, header, defect, entry) -> {
            final EntryFinding finding = defect == null && !checksums ? EntryFinding.UNCHECKED : defect;
            if (finding != null) {
                counts.merge(finding, 1L, Long::sum);
            }
            return ScanControl.CHECK;
        });
        return new Findings(fromIndex, scan.endIndex(), counts, scan.firstDefectIndex(), checksums);
    }

    /**
     * Returns the index after the last entry with a header from the given index on, checking the first entry only and
     * reading only the headers after it
     */
    private static long endIndex(final QueueFiles files, final QueueConfig config, final long fromIndex) {
        return RecoveryScan.scan(files, config, fromIndex, (index, header, defect, entry) -> ScanControl.FIND_END)
                .endIndex();
    }
}
