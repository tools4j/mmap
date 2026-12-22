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
import org.tools4j.mmap.core.internal.BootIds;
import org.tools4j.mmap.core.internal.LockFile;
import org.tools4j.mmap.core.internal.FileIdentity;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.DynamicMapping;
import org.tools4j.mmap.mapping.api.DynamicMutableMapping;
import org.tools4j.mmap.mapping.api.Mappings;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.mapping.config.MappingConfig;
import org.tools4j.mmap.mapping.config.MappingStrategyConfig;
import org.tools4j.mmap.queue.admin.QueueStatus.WriterState;
import org.tools4j.mmap.queue.api.Index;
import org.tools4j.mmap.queue.api.RecoveryRequiredException;
import org.tools4j.mmap.queue.config.ChecksumMode;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.RecoveryMode;
import org.tools4j.mmap.queue.config.SyncMode;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.UUID;

import static org.tools4j.mmap.queue.impl.Headers.NULL_HEADER;
import static org.tools4j.mmap.queue.impl.QueueMappingConfigs.headerMappingConfig;

/**
 * What the first writer to open a queue and the last writer to close it do, while holding the open lock and the
 * {@linkplain QueueWriterLock writer lock} exclusively, and how a reader checks whether it may read the queue, see
 * docs/crash-recovery.md; the admin repairs a queue through {@link QueueRepair}. The first writer releases all
 * appender IDs, as no appender is running, and, if the queue syncs, recovers it unless it is clean, then starts a new
 * term; the last writer ends the term cleanly if all entries are durable. A queue whose sync failed cannot be opened
 * for writing until it is repaired.
 * <p>
 * Allocates mappings, lock files, the ID pool and messages, once per first or last writer, and once per reader queue
 * instance opening a queue that is not clean, not on a hot path. Recoveries, and readers waiting for one or checking
 * the entries themselves, are reported as warnings, with the term that did not end cleanly.
 */
enum QueueRecovery {
    ;
    /** Returned by {@link #openReader} if the queue may be read without waiting for a new term */
    static final long NO_TERM = -1;

    /**
     * Prepares the queue for a writer, failing if a sync of the queue failed, until it is repaired. The first writer
     * releases all appender IDs, and, if the queue syncs and is not clean, recovers it as defined by the recovery mode,
     * then starts a new term, synced to disk before any entry is appended. A recovery and released IDs are reported as
     * a warning.
     *
     * @param files         the queue files
     * @param config        the queue config with the layout of the queue applied
     * @param first         true for the first writer, holding the writer lock exclusively
     * @param source        the queue, the source of warnings
     * @param errorListener the listener warned of the recovery and released IDs
     * @return the index of the last entry kept after the durable index, to be synced, or {@link Index#NULL} if none
     * @throws RecoveryRequiredException if recovering in {@link RecoveryMode#MANUAL MANUAL} mode would remove entries
     * @throws IllegalStateException     if a sync of the queue failed, or mapping fails
     */
    static long openWriter(final QueueFiles files,
                           final QueueConfig config,
                           final boolean first,
                           final Describable source,
                           final ErrorListener errorListener) {
        if (config.syncMode() != SyncMode.ON) {
            if (first) {
                releaseAppenderIds(files, config, source, errorListener);
            }
            return Index.NULL;
        }
        try (final QueueSyncFile syncFile = QueueSyncFile.open(files.syncFile(), AccessMode.READ_WRITE,
                config.lifecycleListener(), errorListener)) {
            if (syncFile.failed()) {
                throw new IllegalStateException("Queue '" + files.queueName() + "' cannot be opened for writing, " +
                        "as a sync to disk failed: fix the cause, then repair it through QueueAdmin");
            }
            if (!first) {
                requireSameHost(files, syncFile);
                return Index.NULL;
            }
            releaseAppenderIds(files, config, source, errorListener);
            final FileIdentity identity = syncFile.identityOfFile();
            final long lastToSync = syncFile.clean(identity) ? Index.NULL :
                    recover(files, config, syncFile, identity, source, errorListener);
            syncFile.startTerm(identity);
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

    /**
     * Checks whether a reader may read the queue, while holding the open lock shared, see docs/crash-recovery.md: it
     * may if the queue does not sync, its sync failed, or it is clean, or if a writer is alive, as that writer
     * recovered the queue when it opened. Otherwise, recovery is due and the reader waits until a writer starts a new
     * term, and the current term is returned. Without write access to the lock files, for instance on a read-only file
     * system, the reader checks the entries itself, as a recovery in {@link RecoveryMode#MANUAL MANUAL} mode would.
     *
     * @param files         the queue files
     * @param config        the queue config with the layout of the queue applied
     * @param source        the queue, the source of warnings
     * @param errorListener the listener of the sync file mapping, warned if the reader waits or checks the entries
     * @return the term after which a new term is to be awaited, or {@link #NO_TERM} if the queue may be read
     * @throws RecoveryRequiredException if the lock files are not writable and the queue has invalid entries, or
     *                                   entries after the durable index that cannot be checked without checksums
     * @throws IllegalStateException     if locking or mapping fails
     */
    static long openReader(final QueueFiles files,
                           final QueueConfig config,
                           final Describable source,
                           final ErrorListener errorListener) {
        if (config.syncMode() != SyncMode.ON) {
            return NO_TERM;
        }
        try (final QueueOpenLock ignored = QueueOpenLock.lockShared(files.openLockFile());
             final QueueSyncFile syncFile = QueueSyncFile.open(files.syncFile(), AccessMode.READ_ONLY,
                     config.lifecycleListener(), errorListener)) {
            final FileIdentity identity = syncFile.identityOfFile();
            if (syncFile.failed() || syncFile.clean(identity)) {
                return NO_TERM;
            }
            return switch (writerState(files)) {
                case ALIVE -> {
                    final UUID bootId = syncFile.bootId();
                    if (otherBoot(bootId)) {
                        errorListener.onWarning(source, "Queue '" + files.queueName() + "' has a writer alive, " +
                                "but its term " + syncFile.term() + " was started on " + otherBootDescription(bootId) +
                                ": a writer of another host, which is not supported, or a stale lock of a host that " +
                                "crashed on a network file system; " + QueueLocks.breakLocksAdvice(files.directory()));
                    }
                    yield NO_TERM;
                }
                case UNKNOWN -> {
                    final RecoveryScan.Result scan = checkEntries(files, config, syncFile, identity, source,
                            errorListener);
                    errorListener.onWarning(source, "Queue '" + files.queueName() + "' is not clean, as " +
                            notCleanCause(syncFile, identity) + ", and its lock files are not writable: checked its " +
                            "entries read-only, all " + scan.entries() + " from index " + scan.fromIndex() + " valid");
                    yield NO_TERM;
                }
                case NONE -> {
                    errorListener.onWarning(source, "Readers of queue '" + files.queueName() + "' wait for a writer " +
                            "to recover it, as " + notCleanCause(syncFile, identity) + ", and no writer is alive");
                    yield syncFile.term();
                }
            };
        }
    }

    /**
     * Requires the term of the writers alive to be started on this host since it booted, as writers of several hosts
     * are not supported: memory-mapped files are not coherent across hosts. Passes if the boot ID of either is unknown.
     *
     * @throws IllegalStateException if the term was started on another host or before a reboot
     */
    private static void requireSameHost(final QueueFiles files, final QueueSyncFile syncFile) {
        final UUID bootId = syncFile.bootId();
        if (otherBoot(bootId)) {
            throw new IllegalStateException("Queue '" + files.queueName() + "' cannot be opened for writing: " +
                    "a writer holds its writer lock, but its term " + syncFile.term() + " was started on " +
                    otherBootDescription(bootId) + ": a writer of another host, which is not supported, as " +
                    "memory-mapped files are not coherent across hosts, or a stale lock of a host that crashed on a " +
                    "network file system; " + QueueLocks.breakLocksAdvice(files.directory()));
        }
    }

    /** Returns whether the boot ID is known and differs from this host's, if known */
    private static boolean otherBoot(final UUID bootId) {
        final UUID current = BootIds.current();
        return bootId != null && current != null && !bootId.equals(current);
    }

    private static String otherBootDescription(final UUID bootId) {
        return "another host, or this host before it rebooted (boot ID " + bootId + ", this host " +
                BootIds.current() + ")";
    }

    /**
     * Returns whether a writer is alive, holding the writer lock shared, while the caller holds the open lock: tested
     * through the reader and writer locks if their files are writable, unknown otherwise, for instance on a read-only
     * file system.
     *
     * @param files the queue files
     * @return the state of the writers
     * @throws IllegalStateException if locking fails
     */
    static WriterState writerState(final QueueFiles files) {
        final boolean lockFilesWritable = Files.isWritable(files.readerLockFile().toPath()) &&
                Files.isWritable(files.writerLockFile().toPath());
        if (!lockFilesWritable) {
            return WriterState.UNKNOWN;
        }
        try (final LockFile readerLock = LockFile.openReadWrite(files.readerLockFile());
             final LockFile writerLock = LockFile.openReadWrite(files.writerLockFile())) {
            return writerAlive(readerLock, writerLock) ? WriterState.ALIVE : WriterState.NONE;
        } catch (final IOException e) {
            throw new IllegalStateException("Opening or closing the lock files of queue '" + files.queueName() +
                    "' failed: " + e, e);
        }
    }

    /**
     * Tests whether a writer is alive, holding the writer lock shared, through a try to lock it exclusively, released
     * at once; the reader lock held exclusively meanwhile makes sure that the try fails for no other test
     */
    private static boolean writerAlive(final LockFile readerLock, final LockFile writerLock) {
        readerLock.lock();
        try {
            if (writerLock.tryLock()) {
                writerLock.unlock();
                return false;
            }
            return true;
        } finally {
            readerLock.unlock();
        }
    }

    /**
     * Checks the entries of a queue that is not clean without changing it, as a reader without write access does, and
     * returns the scan
     */
    private static RecoveryScan.Result checkEntries(final QueueFiles files,
                                                    final QueueConfig config,
                                                    final QueueSyncFile syncFile,
                                                    final FileIdentity identity,
                                                    final Describable source,
                                                    final ErrorListener errorListener) {
        final long durableIndex = trustedDurableIndex(syncFile, identity);
        final RecoveryScan.Result scan = RecoveryScan.scan(files, config, durableIndex + 1, (index, defect) -> {});
        requireNoneInvalid(files, config, syncFile, identity, durableIndex, scan, source, errorListener);
        return scan;
    }

    /**
     * Returns the durable index recovery relies on: none for a copy, as a copy is not known to be on disk, and may
     * have been copied file by file while writers were appending, so that entries before its durable index are torn
     */
    static long trustedDurableIndex(final QueueSyncFile syncFile, final FileIdentity identity) {
        return syncFile.identifies(identity) ? syncFile.persistedIndex() : Index.NULL;
    }

    /** Returns why the queue is not clean, for messages */
    private static String notCleanCause(final QueueSyncFile syncFile, final FileIdentity identity) {
        return !syncFile.identifies(identity) ? "it is a copy, made in term " + syncFile.term() :
                "term " + syncFile.term() + " did not end cleanly";
    }

    private static void releaseAppenderIds(final QueueFiles files,
                                           final QueueConfig config,
                                           final Describable source,
                                           final ErrorListener errorListener) {
        final int[] released;
        try (final QueueMetaFile metaFile = QueueMetaFile.open(files.metaFile(), Headers.MAX_APPENDERS, false,
                config.lifecycleListener(), errorListener)) {
            released = metaFile.releaseAllAppenderIds();
        }
        if (released.length > 0) {
            errorListener.onWarning(source, "Released appender IDs " + Arrays.toString(released) + " of queue '" +
                    files.queueName() + "', held by writers that ended without closing");
        }
    }

    /**
     * Recovers the queue that is not clean as defined by the recovery mode: scans the entries from the one after the
     * {@linkplain #trustedDurableIndex trusted durable index}, then removes entries from the first one not kept;
     * resets the durable index of a copy, so that all its entries kept are synced; reports the recovery as a warning,
     * and returns the last entry kept after the trusted durable index.
     */
    private static long recover(final QueueFiles files,
                                final QueueConfig config,
                                final QueueSyncFile syncFile,
                                final FileIdentity identity,
                                final Describable source,
                                final ErrorListener errorListener) {
        final boolean copy = !syncFile.identifies(identity);
        final long durableIndex = trustedDurableIndex(syncFile, identity);
        final RecoveryScan.Result scan = RecoveryScan.scan(files, config, durableIndex + 1, (index, defect) -> {});
        if (config.durabilityConfig().recoveryMode() == RecoveryMode.MANUAL) {
            requireNoneInvalid(files, config, syncFile, identity, durableIndex, scan, source, errorListener);
        }
        final long keptEnd = keptEnd(config, scan, durableIndex);
        final long removed = removeEntriesFrom(files, config, scan, keptEnd);
        final String removal = removed == 0 ? "removed no entry" : "removed the " + removed + " entries from index " +
                keptEnd + ", " + scan.defects() + " of them invalid";
        final String kept = copy ? "kept " + keptEnd + " entries, to be synced, resetting durable index " +
                syncFile.persistedIndex() + " of the copy" :
                "kept " + (keptEnd - 1 - durableIndex) + " entries after durable index " + durableIndex;
        if (copy) {
            syncFile.lowerDurableIndex(Index.NULL);
        }
        errorListener.onWarning(source, "Recovered queue '" + files.queueName() + "', as " +
                notCleanCause(syncFile, identity) + ": " + removal + ", " + kept + ", with recovery mode " +
                config.durabilityConfig().recoveryMode());
        return keptEnd - 1 > durableIndex ? keptEnd - 1 : Index.NULL;
    }

    /** Returns the index of the first entry not kept as defined by the recovery mode, the end index if all are kept */
    private static long keptEnd(final QueueConfig config, final RecoveryScan.Result scan, final long durableIndex) {
        final RecoveryMode mode = config.durabilityConfig().recoveryMode();
        if (mode == RecoveryMode.AUTO_TRUNCATE_AT_FIRST_INVALID) {
            return validEnd(scan);
        }
        if (mode == RecoveryMode.AUTO_TRUNCATE_TO_DURABLE) {
            return durableIndex + 1;
        }
        return scan.endIndex();
    }

    /** Returns the index of the first invalid entry, the end index if all are valid */
    private static long validEnd(final RecoveryScan.Result scan) {
        return scan.firstDefectIndex() == Index.NULL ? scan.endIndex() : scan.firstDefectIndex();
    }

    /** Removes the entries from the given index to the end of the scan, if any, and returns their number */
    private static long removeEntriesFrom(final QueueFiles files,
                                          final QueueConfig config,
                                          final RecoveryScan.Result scan,
                                          final long fromIndex) {
        final long removed = scan.endIndex() - fromIndex;
        if (removed > 0) {
            removeEntries(files, config, fromIndex, scan.endIndex() - 1);
        }
        return removed;
    }

    /**
     * Throws a recovery required exception if the scan found invalid entries, or, without checksums, entries after the
     * trusted durable index, which cannot be checked, so any entry of a copy, as {@link RecoveryMode#MANUAL MANUAL}
     * recovery does. Also warns before throwing, unlike other errors: the queue stays unusable until it is repaired,
     * which the log should show, also where the application handles the exception without reporting it.
     */
    private static void requireNoneInvalid(final QueueFiles files,
                                           final QueueConfig config,
                                           final QueueSyncFile syncFile,
                                           final FileIdentity identity,
                                           final long durableIndex,
                                           final RecoveryScan.Result scan,
                                           final Describable source,
                                           final ErrorListener errorListener) {
        final boolean unchecked = config.checksumMode() != ChecksumMode.ON && scan.endIndex() > durableIndex + 1;
        if (scan.defects() == 0 && !unchecked) {
            return;
        }
        final String found = scan.defects() > 0 ?
                scan.defects() + " invalid entries, the first at index " + scan.firstDefectIndex() :
                (scan.endIndex() - durableIndex - 1) + " entries after the durable index, which cannot be checked " +
                        "without checksums";
        final RecoveryRequiredException exception = new RecoveryRequiredException("Queue '" + files.queueName() +
                "' requires recovery, as " + notCleanCause(syncFile, identity) + ": " + found +
                ", with durable index " + durableIndex + " and end index " + scan.endIndex() + "; inspect and repair it through QueueAdmin",
                durableIndex, scan.endIndex(), scan.defects(), scan.firstDefectIndex());
        errorListener.onWarning(source, exception.getMessage());
        throw exception;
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
