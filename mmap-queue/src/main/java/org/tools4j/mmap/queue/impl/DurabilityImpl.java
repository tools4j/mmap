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

import org.tools4j.mmap.core.base.Closeable;
import org.tools4j.mmap.core.base.Describable;
import org.tools4j.mmap.core.base.ErrorListener;
import org.tools4j.mmap.core.base.LifecycleListener;
import org.tools4j.mmap.core.base.NanoClock;
import org.tools4j.mmap.core.internal.Closeables;
import org.tools4j.mmap.core.internal.SystemProperties;
import org.tools4j.mmap.core.idle.Idler;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.AsyncRuntime;
import org.tools4j.mmap.mapping.impl.RecurringRunner;
import org.tools4j.mmap.mapping.impl.RecurringRunner.StoppableRecurring;
import org.tools4j.mmap.queue.api.Durability;
import org.tools4j.mmap.queue.api.Index;
import org.tools4j.mmap.queue.api.SyncState;
import org.tools4j.mmap.queue.config.DurabilityConfig;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.QueueConfigurations;
import org.tools4j.mmap.queue.config.SyncMode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.core.internal.CacheLines.PADDING_LENGTH;

/**
 * Implementation of {@link Durability}, one per queue instance, in two parts. The state part reads the
 * {@link QueueSyncFile} opened read-only when first needed and shared by all threads (its mapping is fixed, and reading
 * it changes no state), and holds the requested index; it stays usable until the queue is closed. The syncer part, a
 * {@link SyncTask} on the syncer runtime, syncs the entries of a queue instance that can append: it is created and
 * started on creation of the durability if the queue instance syncs at an interval, else by the first request or by
 * {@link #startSyncing()}, and aborts after an error, until a new task is started by {@link #startSyncing()}.
 * <p>
 * Closing is not part of the API: the queue closes its durability through the {@linkplain #closer() closer}, which stops
 * the task within the close timeout, after a final sync up to the requested index, then closes the sync file.
 */
final class DurabilityImpl implements Durability, Describable {
    private static final int PADDING = PADDING_LENGTH / Long.BYTES;
    private static final int REQUESTED_INDEX = PADDING;

    private final QueueFiles files;
    private final AccessMode accessMode;
    private final long syncIntervalNanos;
    private final long activeWindowSyncIntervalNanos;
    private final int activeWindowSize;
    private final Supplier<? extends QueueConfig> config;
    private final Supplier<? extends AsyncRuntime> syncerRuntimeSupplier;
    private final long maxSyncLagNanos;
    private final long maxSyncRoundTimeNanos;
    private final long closeTimeoutNanos;
    private final LifecycleListener lifecycleListener;
    private final ErrorListener errorListener;
    private final NanoClock clock;
    private final AtomicReference<QueueSyncFile> syncFile = new AtomicReference<>();
    /** The requested index, padded on both sides, as appending threads raise it while the syncer reads it */
    private final AtomicLongArray requested = new AtomicLongArray(REQUESTED_INDEX + 1 + PADDING);
    /** The sync task, null until syncing starts, replaced by a new one when syncing is started after it aborted */
    private final AtomicReference<SyncTask> task = new AtomicReference<>();
    private final Closeable closer = new Closer();
    /**
     * The term of a queue that is not clean, after which readers wait for a new term, the sign that a writer recovered
     * the queue; {@link QueueRecovery#NO_TERM} once readers may read the queue
     */
    private volatile long pendingTerm = QueueRecovery.NO_TERM;
    private volatile boolean closed;

    /**
     * Creates the durability of a queue instance, and starts syncing if it can append and syncs at an interval, or
     * has entries to sync on open.
     *
     * @param files             the files of the queue
     * @param accessMode        the access mode of the queue instance, read-write if it can append
     * @param syncIndex         the index of the last entry to sync on open, for instance kept by the recovery of
     *                          the queue, or {@link Index#NULL} if none; ignored if the queue instance cannot
     *                          append or the queue does not sync
     * @param durabilityConfig  the durability configuration with sync interval, syncer runtime supplier, invoked
     *                          when syncing starts or restarts, max sync lag and close timeout
     * @param config            the config in effect, with the queue layout; returning null until the queue
     *                          exists, which a queue instance that can append never does
     * @param lifecycleListener the listener of the sync file mappings
     * @param errorListener     the listener notified about errors aborting the sync task, and warned when syncing
     *                          falls or lags behind
     * @param clock             the clock of the sync interval, of waiting for a sync and of the syncer's warnings
     * @throws RuntimeException if syncing cannot be started
     */
    DurabilityImpl(final QueueFiles files,
                   final AccessMode accessMode,
                   final long syncIndex,
                   final DurabilityConfig durabilityConfig,
                   final Supplier<? extends QueueConfig> config,
                   final LifecycleListener lifecycleListener,
                   final ErrorListener errorListener,
                   final NanoClock clock) {
        this.files = requireNonNull(files);
        this.accessMode = requireNonNull(accessMode);
        this.syncIntervalNanos = durabilityConfig.syncIntervalNanos();
        this.activeWindowSyncIntervalNanos = durabilityConfig.activeWindowSyncIntervalNanos();
        this.activeWindowSize = QueueConfigurations.defaultActiveWindowSize();
        this.syncerRuntimeSupplier = requireNonNull(durabilityConfig.syncerRuntimeSupplier());
        this.maxSyncLagNanos = durabilityConfig.maxSyncLagNanos();
        this.maxSyncRoundTimeNanos = durabilityConfig.maxSyncRoundTimeNanos();
        this.closeTimeoutNanos = durabilityConfig.closeTimeoutNanos();
        this.config = requireNonNull(config);
        this.lifecycleListener = requireNonNull(lifecycleListener);
        this.errorListener = requireNonNull(errorListener);
        this.clock = requireNonNull(clock);
        this.requested.set(REQUESTED_INDEX, syncIndex);
        if (accessMode == AccessMode.READ_WRITE && (syncIntervalNanos > 0 || syncIndex != Index.NULL)) {
            try {
                if (syncFileIfSyncing() != null) {
                    SyncTask.start(this, null);
                }
            } catch (final RuntimeException e) {
                Closeables.closeOnFailure(closer, e);
                throw e;
            }
        }
    }

    /**
     * Returns the closer of this durability, for the queue only, after closing its appenders: closing stops the sync
     * task within the close timeout, after a final sync up to the requested index, which covers the entries of the
     * appenders closed, and closes the sync file.
     *
     * @return the closer
     */
    Closeable closer() {
        return closer;
    }

    @Override
    public long durableIndex() {
        final QueueSyncFile file = syncFileIfSyncing();
        return file == null ? Index.NULL : file.visibleIndex();
    }

    /**
     * Returns the current term of the queue, the one of its writers, see docs/crash-recovery.md.
     *
     * @return the term, or {@link QueueRecovery#NO_TERM} if the queue does not sync, or does not exist yet
     */
    long term() {
        final QueueSyncFile file = syncFileIfSyncing();
        return file == null ? QueueRecovery.NO_TERM : file.term();
    }

    /**
     * Makes readers wait for a new term after the given one, as the queue requires recovery by a writer, see
     * {@link QueueRecovery#openReader}; to be invoked before readers read the queue.
     *
     * @param term the term of the queue that is not clean, or {@link QueueRecovery#NO_TERM} if readers may read it
     */
    void awaitNewTerm(final long term) {
        pendingTerm = term;
    }

    /**
     * Returns true while readers wait for a writer to recover the queue: until the sync file holds a new term. Reads
     * the term once per invocation while waiting, and allocates nothing.
     *
     * @return true if recovery by a writer is pending
     */
    boolean recoveryPending() {
        final long term = pendingTerm;
        if (term == QueueRecovery.NO_TERM) {
            return false;
        }
        final QueueSyncFile file = syncFileIfSyncing();
        if (file != null && file.term() == term) {
            return true;
        }
        //NOTE: racing threads write the same value, and the term never returns to the one waited upon
        pendingTerm = QueueRecovery.NO_TERM;
        return false;
    }

    @Override
    public SyncState syncState() {
        final QueueSyncFile file = syncFileIfSyncing();
        if (file == null) {
            return SyncState.OFF;
        }
        if (recoveryPending()) {
            return SyncState.RECOVERY_PENDING;
        }
        if (file.failed()) {
            return SyncState.FAILED;
        }
        return abortedBy() != null ? SyncState.ABORTED : SyncState.OK;
    }

    @Override
    public long syncIntervalNanos() {
        return syncIntervalNanos;
    }

    @Override
    public long requestSync(final long index) {
        final QueueSyncFile file = requestableSyncFile();
        raiseRequestedIndex(index);
        startIfNotStarted();
        return file.visibleIndex();
    }

    @Override
    public long sync(final long index, final long maxWait, final TimeUnit unit) {
        final QueueSyncFile file = requestableSyncFile();
        raiseRequestedIndex(index);
        startIfNotStarted();
        final long start = clock.nanoTime();
        final long maxWaitNanos = unit.toNanos(maxWait);
        final Idler idler = Idler.backoff();
        int idleCount = 0;
        long durable;
        while ((durable = file.visibleIndex()) < index && clock.nanoTime() - start < maxWaitNanos) {
            idleCount = idler.idle(idleCount);
            raiseRequestedIndex(index);
            validateNotClosed();
            validateNotFailedOrAborted(file);
        }
        return durable;
    }

    @Override
    public void startSyncing() {
        validateNotFailed(writableSyncFile());
        final SyncTask current = task.get();
        if (current == null || current.aborted()) {
            //NOTE: an aborted task has deregistered, so its runtime has stopped if it stops when its last task
            //      deregisters, and the supplier is asked for the runtime again
            SyncTask.start(this, current);
        }
    }

    /** Starts syncing unless it was started before; allocates the task when it starts */
    private void startIfNotStarted() {
        if (task.get() == null) {
            SyncTask.start(this, null);
        }
    }

    /** Returns the error that aborted the sync task, null unless it was aborted */
    private Throwable abortedBy() {
        final SyncTask current = task.get();
        return current == null ? null : current.abortedBy();
    }

    /**
     * Requests the entries up to the given index to be synced when an appender closes, like
     * {@link #requestSync(long)} but without throwing: does nothing if the queue does not sync, syncing failed or was
     * aborted, or the entries are durable already, and reports a failure to start syncing to the error listener.
     *
     * @param index the index up to which the entries are to be synced, the last entry known to the appender
     */
    void requestSyncOnAppenderClose(final long index) {
        if (closed || accessMode == AccessMode.READ_ONLY) {
            return;
        }
        final QueueSyncFile file = syncFileIfSyncing();
        if (file == null || file.failed() || abortedBy() != null || index <= file.visibleIndex()) {
            return;
        }
        raiseRequestedIndex(index);
        try {
            startIfNotStarted();
        } catch (final RuntimeException e) {
            errorListener.onError(this, "Starting to sync failed when closing an appender", e);
        }
    }

    /** Returns the requested index, the highest index requested so far, {@link Index#NULL} if none */
    long requestedIndex() {
        //NOTE: acquire pairs with the raising CAS, so that the syncer sees the entries appended before the request
        return requested.getAcquire(REQUESTED_INDEX);
    }

    private void raiseRequestedIndex(final long index) {
        //NOTE: volatile, as the syncer lowers a requested index beyond the committed entries: the entry to sync was
        //      committed before this read, so if it reads a requested index not below the given one and the syncer
        //      lowers it afterwards, the syncer sees the entry, see SyncTask.lowerRequestBeyondCommitted()
        long current = requested.get(REQUESTED_INDEX);
        while (current < index) {
            final long witness = requested.compareAndExchange(REQUESTED_INDEX, current, index);
            if (witness == current) {
                return;
            }
            current = witness;
        }
    }

    /** Returns the sync file of a queue whose entries can be requested to be synced, throwing otherwise */
    private QueueSyncFile requestableSyncFile() {
        final QueueSyncFile file = writableSyncFile();
        validateNotFailedOrAborted(file);
        return file;
    }

    /** Returns the sync file of a queue instance that can append and syncs, throwing otherwise */
    private QueueSyncFile writableSyncFile() {
        if (accessMode == AccessMode.READ_ONLY) {
            throw new IllegalStateException("Queue '" + files.queueName() + "' is read-only, its entries are synced " +
                    "by queue instances that can append");
        }
        //NOTE: a read-write queue exists, so null means that it does not sync
        final QueueSyncFile file = syncFileIfSyncing();
        if (file == null) {
            throw new IllegalStateException("Queue '" + files.queueName() + "' does not sync its entries, " +
                    "its sync mode is " + SyncMode.OFF);
        }
        return file;
    }

    private void validateNotFailedOrAborted(final QueueSyncFile file) {
        validateNotFailed(file);
        final Throwable failure = abortedBy();
        if (failure != null) {
            throw new IllegalStateException("Syncing of queue '" + files.queueName() + "' was aborted after an " +
                    "error, until it is started again", failure);
        }
    }

    private void validateNotFailed(final QueueSyncFile file) {
        if (file.failed()) {
            throw new UncheckedIOException(new IOException("A sync of queue '" + files.queueName() + "' failed: " +
                    "its entries are synced no more until it is repaired"));
        }
    }

    private void validateNotClosed() {
        if (closed) {
            throw new IllegalStateException("Queue '" + files.queueName() + "' is closed");
        }
    }

    /** Returns the sync file, or null if the queue does not sync, or does not exist yet */
    private QueueSyncFile syncFileIfSyncing() {
        validateNotClosed();
        final QueueSyncFile existing = syncFile.get();
        if (existing != null) {
            return existing;
        }
        final QueueConfig current = config.get();
        if (current == null || current.syncMode() != SyncMode.ON) {
            return null;
        }
        final QueueSyncFile created = QueueSyncFile.open(files.syncFile(), AccessMode.READ_ONLY, lifecycleListener,
                errorListener);
        final QueueSyncFile winner = syncFile.compareAndExchange(null, created);
        if (winner != null) {
            created.close();
            return winner;
        }
        //NOTE: the closer may have missed the mapping if it ran concurrently, so we close it ourselves unless it did
        if (closed) {
            if (syncFile.compareAndSet(created, null)) {
                created.close();
            }
            validateNotClosed();
        }
        return created;
    }

    @Override
    public StringBuilder describeTo(final StringBuilder sb) {
        return sb.append("DurabilityImpl")
                .append(":queue=").append(files.queueName())
                .append("|syncInterval=").append(SystemProperties.formatDurationNanos(syncIntervalNanos))
                .append("|syncTask=").append(syncTaskState())
                .append("|closed=").append(closed);
    }

    private Object syncTaskState() {
        final SyncTask current = task.get();
        return current == null ? "NOT_STARTED" : current.state();
    }

    @Override
    public String toString() {
        return Describable.describe(this);
    }

    /** Closes the durability, private so that users cannot close it through a cast */
    private final class Closer implements Closeable {
        @Override
        public boolean isClosed() {
            return closed;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            final SyncTask current = task.get();
            if (current != null) {
                current.close();
            }
            final QueueSyncFile file = syncFile.getAndSet(null);
            if (file != null) {
                file.close();
            }
        }
    }

    /**
     * The task syncing the entries on the syncer runtime, in rounds when entries are requested and at the sync
     * interval, back to back while rounds are capped.
     * <p>
     * A task is created by {@link #start(DurabilityImpl, SyncTask)}, which publishes it in place of the expected task
     * and only then gets the runtime and starts running it, so that threads racing to start syncing ask the runtime
     * supplier only once. Its {@link RecurringRunner} stops it within the close timeout, the task running the final
     * rounds up to the requested index while stopping gracefully, then closing the syncer; the runner also aborts it
     * after an error. The syncer and the round fields are used by the runtime thread only, or by the closing thread
     * once the runtime has stopped.
     */
    private final class SyncTask implements StoppableRecurring {
        /** Assigned once the task runs; null until then, or if starting to run it failed */
        private volatile RecurringRunner runner;
        /** The error of starting to run the task, null unless that failed */
        private volatile Throwable startFailure;
        private QueueSyncer syncer;
        private boolean capped;
        /** Whether the next round defers no page, as a request lowered before it may have covered any entry */
        private boolean syncAll;
        private boolean finalRoundRun;
        private long lastRoundNanos;

        private SyncTask() {}

        /**
         * Starts a new task in place of the expected one, null if syncing has not started, or the aborted task; does
         * nothing if another thread started a task first. Allocates the task, its runner and registration.
         *
         * @param owner    the durability whose task is started
         * @param expected the current task, null or aborted
         * @throws RuntimeException if getting the runtime or registering with it fails, aborting the new task
         */
        static void start(final DurabilityImpl owner, final SyncTask expected) {
            final SyncTask created = owner.new SyncTask();
            if (owner.task.compareAndSet(expected, created)) {
                created.run();
            }
        }

        private void run() {
            try {
                runner = RecurringRunner.start(syncerRuntimeSupplier.get(), this, closeTimeoutNanos, true,
                        DurabilityImpl.this, errorListener);
            } catch (final Throwable t) {
                startFailure = t;
                throw t;
            }
        }

        /**
         * Returns the error that aborted the task once it has deregistered, null unless it was aborted: a restarted
         * task registers only after the aborted one deregistered
         */
        Throwable abortedBy() {
            final RecurringRunner current = runner;
            return current == null ? startFailure : current.failure();
        }

        boolean aborted() {
            return abortedBy() != null;
        }

        @Override
        public int execute() {
            return due() ? round() : 0;
        }

        /**
         * Returns true if a round is due: the last round was capped, an index after the durable index is requested, or
         * the sync interval elapsed since the last round.
         */
        private boolean due() {
            if (capped || requestedIndex() > syncer().durableIndex()) {
                return true;
            }
            return syncIntervalNanos > 0 && clock.nanoTime() - lastRoundNanos >= syncIntervalNanos;
        }

        /** Runs a round, returning 1 if it was capped, so that the next follows right away, and 0 otherwise */
        private int round() {
            lastRoundNanos = clock.nanoTime();
            final long requestedIndex = syncAll ? Long.MAX_VALUE : requestedIndex();
            syncAll = false;
            capped = syncer().sync(requestedIndex);
            if (!capped) {
                lowerRequestBeyondCommitted();
            }
            return capped ? 1 : 0;
        }

        /**
         * Lowers a requested index beyond the end of a round that was not capped, the last committed entry when the
         * round scanned, to that end, so that a request of an index not appended yet does not keep a round due after
         * every append until the index is reached.
         * <p>
         * A requester whose index was not beyond the requested index before it was lowered did not raise it, but
         * committed its entry before reading the requested index: lowering it before reading the next header, both
         * with volatile semantics, sees that entry then, and the requested index is raised to the entry after the end,
         * the next round deferring no page, so that it syncs all entries committed by then, the lost request among
         * them. The end is the last entry the round scanned, not the durable index, which may stop before deferred
         * entries: a request of a committed entry is never lowered.
         */
        private void lowerRequestBeyondCommitted() {
            final long end = syncer.scannedIndex();
            final long current = requestedIndex();
            if (current > end && requested.compareAndSet(REQUESTED_INDEX, current, end)
                    && syncer.committedAfter(end)) {
                raiseRequestedIndex(end + 1);
                syncAll = true;
            }
        }

        /**
         * Runs a final round if the requested index is not durable yet: the first one, then one more as long as the
         * last was capped. The requested index bounds the final rounds, as other queue instances may keep appending;
         * it covers the entries of the appenders of this queue instance, which request their entries to be synced
         * when the queue closes them.
         */
        @Override
        public boolean finish() {
            if ((!finalRoundRun || capped) && requestedIndex() > syncer().durableIndex()) {
                finalRoundRun = true;
                round();
                return false;
            }
            return true;
        }

        /** Closes the syncer */
        @Override
        public void terminate() {
            if (syncer != null) {
                final QueueSyncer closing = syncer;
                syncer = null;
                closing.close();
            }
        }

        private QueueSyncer syncer() {
            if (syncer == null) {
                syncer = new QueueSyncer(files, config.get(), activeWindowSyncIntervalNanos, maxSyncLagNanos,
                        maxSyncRoundTimeNanos, errorListener, QueueSyncer.ROUND_LIMIT, activeWindowSize,
                        clock);
            }
            return syncer;
        }

        /**
         * Stops the task within the close timeout, after a final sync up to the requested index unless it aborted,
         * waiting with a back-off; if the runtime has stopped, the final sync runs on the calling thread.
         */
        void close() {
            //NOTE: runner is null only if starting to run the task failed, or if a start races the close, which the
            //      queue's close contract rules out
            final RecurringRunner current = runner;
            if (current != null) {
                current.stop();
            }
        }

        /** Returns the runner describing the state of the task, or why it is not running */
        Object state() {
            final RecurringRunner current = runner;
            if (current != null) {
                return current;
            }
            return startFailure != null ? "START_FAILED" : "STARTING";
        }

        @Override
        public String toString() {
            return "SyncTask";
        }
    }
}
