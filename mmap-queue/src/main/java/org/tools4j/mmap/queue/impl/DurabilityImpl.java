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
import org.tools4j.mmap.core.internal.Closeables;
import org.tools4j.mmap.core.internal.SystemProperties;
import org.tools4j.mmap.core.idle.Idler;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.AsyncRuntime;
import org.tools4j.mmap.mapping.api.AsyncRuntime.Recurring;
import org.tools4j.mmap.queue.api.Durability;
import org.tools4j.mmap.queue.api.Index;
import org.tools4j.mmap.queue.api.SyncState;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.SyncMode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.core.internal.CacheLines.CACHE_LINE_LENGTH;

/**
 * Implementation of {@link Durability}, one per queue instance, in two parts. The state part reads the
 * {@link QueueSyncFile} opened read-only when first needed and shared by all threads (its mapping is fixed, and reading
 * it changes no state), and holds the requested index; it stays usable until the queue is closed. The syncer part, a
 * {@link SyncTask} on the syncer runtime, syncs the entries of a queue instance that can append: it is created and
 * started on creation of the durability if the queue instance syncs at an interval, else by the first request or by
 * {@link #startSyncing()}, and aborts after an error, until a new task is started by {@link #startSyncing()}.
 * <p>
 * Closing is not part of the API: the queue closes its durability through the {@linkplain #closer() closer}, which hands
 * the task a final sync of all entries appended so far, waits until it is done, then closes the sync file.
 */
final class DurabilityImpl implements Durability, Describable {
    private static final int PADDING = CACHE_LINE_LENGTH / Long.BYTES;
    private static final int REQUESTED_INDEX = PADDING;

    private final QueueFiles files;
    private final AccessMode accessMode;
    private final long syncIntervalNanos;
    private final Supplier<? extends QueueConfig> config;
    private final Supplier<? extends AsyncRuntime> syncerRuntimeSupplier;
    private final LifecycleListener lifecycleListener;
    private final ErrorListener errorListener;
    private final AtomicReference<QueueSyncFile> syncFile = new AtomicReference<>();
    /** The requested index alone on its cache line, as appending threads raise it while the syncer reads it */
    private final AtomicLongArray requested = new AtomicLongArray(REQUESTED_INDEX + 1 + PADDING);
    /** The sync task, null until syncing starts, replaced by a new one when syncing is started after it aborted */
    private final AtomicReference<SyncTask> task = new AtomicReference<>();
    private final Closeable closer = new Closer();
    private volatile boolean closed;

    /**
     * Creates the durability of a queue instance, and starts syncing if it can append and syncs at an interval.
     *
     * @param files                 the files of the queue
     * @param accessMode            the access mode of the queue instance, read-write if it can append
     * @param syncIntervalNanos     the sync interval, zero to sync on request only
     * @param config                the config in effect, with the queue layout; returning null until the queue
     *                              exists, which a queue instance that can append never does
     * @param syncerRuntimeSupplier supplies the runtime of the sync task, invoked when syncing starts or restarts
     * @param lifecycleListener     the listener of the sync file mappings
     * @param errorListener         the listener notified about errors aborting the sync task, and warned when syncing
     *                              falls behind
     * @throws RuntimeException if syncing at an interval cannot be started
     */
    DurabilityImpl(final QueueFiles files,
                   final AccessMode accessMode,
                   final long syncIntervalNanos,
                   final Supplier<? extends QueueConfig> config,
                   final Supplier<? extends AsyncRuntime> syncerRuntimeSupplier,
                   final LifecycleListener lifecycleListener,
                   final ErrorListener errorListener) {
        this.files = requireNonNull(files);
        this.accessMode = requireNonNull(accessMode);
        this.syncIntervalNanos = syncIntervalNanos;
        this.config = requireNonNull(config);
        this.syncerRuntimeSupplier = requireNonNull(syncerRuntimeSupplier);
        this.lifecycleListener = requireNonNull(lifecycleListener);
        this.errorListener = requireNonNull(errorListener);
        this.requested.set(REQUESTED_INDEX, Index.NULL);
        if (accessMode == AccessMode.READ_WRITE && syncIntervalNanos > 0) {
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
     * Returns the closer of this durability, for the queue only: closing hands the sync task a final sync of all
     * entries appended so far, waits until it is done, backing off, and closes the sync file.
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

    @Override
    public SyncState syncState() {
        final QueueSyncFile file = syncFileIfSyncing();
        if (file == null) {
            return SyncState.OFF;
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
        final long start = System.nanoTime();
        final long maxWaitNanos = unit.toNanos(maxWait);
        final Idler idler = Idler.backoff();
        int idleCount = 0;
        long durable;
        while ((durable = file.visibleIndex()) < index && System.nanoTime() - start < maxWaitNanos) {
            idleCount = idler.idle(idleCount);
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
     * @param index the index up to which the entries are to be synced, the last of the queue when the appender closes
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
        //NOTE: opaque suffices, the CAS checks the value read
        long current = requested.getOpaque(REQUESTED_INDEX);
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
            throw new IllegalStateException("Queue " + files.queueName() + " is read-only, its entries are synced " +
                    "by queue instances that can append");
        }
        //NOTE: a read-write queue exists, so null means that it does not sync
        final QueueSyncFile file = syncFileIfSyncing();
        if (file == null) {
            throw new IllegalStateException("Queue " + files.queueName() + " does not sync its entries, " +
                    "its sync mode is " + SyncMode.OFF);
        }
        return file;
    }

    private void validateNotFailedOrAborted(final QueueSyncFile file) {
        validateNotFailed(file);
        final Throwable failure = abortedBy();
        if (failure != null) {
            throw new IllegalStateException("Syncing of queue " + files.queueName() + " was aborted after an " +
                    "error, until it is started again", failure);
        }
    }

    private void validateNotFailed(final QueueSyncFile file) {
        if (file.failed()) {
            throw new UncheckedIOException(new IOException("A sync of queue " + files.queueName() + " failed: " +
                    "its entries are synced no more until it is repaired"));
        }
    }

    private void validateNotClosed() {
        if (closed) {
            throw new IllegalStateException("Queue is closed: " + files.queueName());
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
        return current == null ? "NOT_STARTED" : current.state.get();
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
     * A task is created RUNNING by {@link #start(DurabilityImpl, SyncTask)}, which publishes it in place of the
     * expected task and only then gets the runtime and registers, so that threads racing to start syncing ask the
     * runtime supplier only once. Its state is the synchronization point: {@link #close()} moves it from RUNNING to
     * CLOSE_REQUESTED and waits for the task to finish, a final sync on the runtime thread, which moves it to CLOSED.
     * A task aborting after an error, or failing to register, records the error, deregisters and moves to CLOSED
     * too. The syncer and the round fields are used by the runtime thread only,
     * or by the closing thread once the runtime has stopped.
     */
    private final class SyncTask implements Recurring {
        private enum State {RUNNING, CLOSE_REQUESTED, CLOSED}
        private final AtomicReference<State> state = new AtomicReference<>(State.RUNNING);
        /** Assigned before registering, which publishes it to the runtime thread */
        private volatile AsyncRuntime runtime;
        /** The error that aborted the task, written before it moves to CLOSED; null unless aborted */
        private volatile Throwable failure;
        private QueueSyncer syncer;
        private boolean capped;
        private long lastRoundNanos;

        private SyncTask() {}

        /**
         * Starts a new task in place of the expected one, null if syncing has not started, or the aborted task; does
         * nothing if another thread started a task first. Allocates the task, and the registration with the runtime.
         *
         * @param owner    the durability whose task is started
         * @param expected the current task, null or aborted
         * @throws RuntimeException if getting the runtime or registering with it fails, aborting the new task
         */
        static void start(final DurabilityImpl owner, final SyncTask expected) {
            final SyncTask created = owner.new SyncTask();
            if (owner.task.compareAndSet(expected, created)) {
                created.register();
            }
        }

        private void register() {
            try {
                final AsyncRuntime syncerRuntime = syncerRuntimeSupplier.get();
                runtime = syncerRuntime;
                syncerRuntime.register(this);
            } catch (final Throwable t) {
                failure = t;
                state.set(State.CLOSED);
                throw t;
            }
        }

        /**
         * Returns the error that aborted the task once it has deregistered, null unless it was aborted: a restarted
         * task registers only after the aborted one deregistered
         */
        Throwable abortedBy() {
            return state.get() == State.CLOSED ? failure : null;
        }

        boolean aborted() {
            return abortedBy() != null;
        }

        @Override
        public int execute() {
            final State current = state.get();
            if (current == State.RUNNING) {
                try {
                    return due() ? round() : 0;
                } catch (final Throwable t) {
                    //NOTE: also errors, which would otherwise end the runtime thread, shared by default
                    abort(t);
                }
            }
            if (current == State.CLOSE_REQUESTED) {
                finish();
            }
            return 0;
        }

        /**
         * Returns true if a round is due: the last round was capped, an index after the durable index is requested, or
         * the sync interval elapsed since the last round.
         */
        private boolean due() {
            if (capped || requestedIndex() > syncer().durableIndex()) {
                return true;
            }
            return syncIntervalNanos > 0 && System.nanoTime() - lastRoundNanos >= syncIntervalNanos;
        }

        /** Runs a round, returning 1 if it was capped, so that the next follows right away, and 0 otherwise */
        private int round() {
            lastRoundNanos = System.nanoTime();
            capped = syncer().sync();
            return capped ? 1 : 0;
        }

        private void abort(final Throwable cause) {
            failure = cause;
            errorListener.onError(DurabilityImpl.this, "Syncing was aborted after an error", cause);
            stop();
        }

        /** Syncs all entries appended so far, unless the task was aborted, then stops */
        private void finish() {
            try {
                if (failure == null) {
                    final QueueSyncer finalSyncer = syncer();
                    while (finalSyncer.sync()) {
                        //next round right away, until the last committed entry
                    }
                }
            } catch (final Throwable t) {
                errorListener.onError(DurabilityImpl.this, "Final sync on close failed", t);
            } finally {
                stop();
            }
        }

        private QueueSyncer syncer() {
            if (syncer == null) {
                syncer = new QueueSyncer(files, config.get(), errorListener);
            }
            return syncer;
        }

        /** Closes the syncer and deregisters, before moving to CLOSED, also if closing the syncer throws */
        private void stop() {
            try {
                if (syncer != null) {
                    final QueueSyncer closing = syncer;
                    syncer = null;
                    closing.close();
                }
            } finally {
                try {
                    runtime.deregister(this);
                } finally {
                    state.set(State.CLOSED);
                }
            }
        }

        /**
         * Hands the task a final sync unless it aborted, and waits until it is done, backing off; if the runtime has
         * stopped meanwhile, the final sync runs on the calling thread.
         */
        void close() {
            if (!state.compareAndSet(State.RUNNING, State.CLOSE_REQUESTED)) {
                return;
            }
            //NOTE: backing off rather than spinning, as the final sync takes milliseconds, up to seconds with a backlog,
            //      and a spinning thread would compete with the syncer for a core; closing is not latency-critical
            final Idler idler = Idler.backoff();
            int idleCount = 0;
            while (state.get() != State.CLOSED) {
                final AsyncRuntime syncerRuntime = runtime;
                //NOTE: the runtime sets its stopped state after its last execute, so CLOSED is visible if it finished
                if (syncerRuntime != null && !syncerRuntime.isRunning() && state.get() != State.CLOSED) {
                    finish();
                    return;
                }
                idleCount = idler.idle(idleCount);
            }
        }
    }
}
