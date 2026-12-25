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
import org.tools4j.mmap.core.internal.FileStores;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.mapping.api.ReadOnlyOpenMode;
import org.tools4j.mmap.mapping.api.ReadWriteOpenMode;
import org.tools4j.mmap.queue.api.Appender;
import org.tools4j.mmap.queue.api.Durability;
import org.tools4j.mmap.queue.api.EntryIterator;
import org.tools4j.mmap.queue.api.EntryReader;
import org.tools4j.mmap.queue.api.Index;
import org.tools4j.mmap.queue.api.IndexReader;
import org.tools4j.mmap.queue.api.Poller;
import org.tools4j.mmap.queue.api.Queue;
import org.tools4j.mmap.queue.config.AppenderConfig;
import org.tools4j.mmap.queue.config.IndexReaderConfig;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.QueueLayoutConfig;
import org.tools4j.mmap.queue.config.ReaderConfig;
import org.tools4j.mmap.queue.config.SyncMode;

import java.io.File;
import java.io.UncheckedIOException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import static java.util.Objects.requireNonNull;

/**
 * Implementation of {@link Queue} that allows a multiple writing threads and
 * multiple reading threads, when each thread creates their own instances of
 * {@link #createAppender() appender}, {@link #createPoller() poller} etc.
 */
public final class QueueImpl implements Queue, Describable {
    private final QueueFiles files;
    private final QueueConfig config;
    private final LifecycleListener lifecycleListener;
    private final ErrorListener errorListener;
    /** Config in effect, with the queue layout from the meta file; null until the queue exists (lazy read-only only) */
    private final AtomicReference<QueueConfig> effectiveConfig;
    private final Factory<ReaderConfig, Poller> pollerFactory;
    private final Factory<ReaderConfig, EntryReader> entryReaderFactory;
    private final Factory<ReaderConfig, EntryIterator> entryIteratorFactory;
    private final Factory<IndexReaderConfig, IndexReader> indexReaderFactory;
    private final Factory<AppenderConfig, Appender> appenderFactory;
    /** Meta file holding the appender IDs, null in read-only mode; closed last, after appenders released their IDs */
    private final QueueMetaFile metaFile;
    private final DurabilityImpl durability;
    /** The writer lock held shared while the queue instance is open for writing, null in read-only mode */
    private final QueueWriterLock writerLock;
    /**
     * The term of the queue when this instance opened it, described in events; zero while opening, and
     * {@link QueueRecovery#NO_TERM} if the queue does not sync or was opened lazily before it existed
     */
    private final long openTerm;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final java.util.Queue<Registration> registrations = new ConcurrentLinkedQueue<>();

    public QueueImpl(final File file, final OpenMode openMode, final QueueConfig queueConfig) {
        this.files = new QueueFiles(file);
        this.config = queueConfig.toImmutableQueueConfig();
        this.lifecycleListener = config.lifecycleListener();
        this.errorListener = config.errorListener();
        validateParentDirExists(files.directory());
        QueueLayoutConfigImpl.of(config, files.directory());//validates the configuration, also for an existing queue
        warnIfOnNetworkFileSystem();
        final OpenedQueue opened = openQueue(openMode);
        this.effectiveConfig = new AtomicReference<>(opened.config());
        this.writerLock = opened.writerLock();

        final Supplier<QueueConfig> effectiveConfigSupplier = this::effectiveConfig;
        try {
            this.durability = new DurabilityImpl(files, openMode.accessMode(), opened.syncIndex(),
                    config.durabilityConfig(), effectiveConfigSupplier, lifecycleListener, errorListener,
                    NanoClock.SYSTEM);
        } catch (final Throwable t) {
            if (writerLock != null) {
                Closeables.closeOnFailure(writerLock, t);
            }
            throw t;
        }
        durability.awaitNewTerm(opened.pendingTerm());
        this.openTerm = durability.term();
        final Supplier<QueueConfig> readableConfigSupplier = this::readableConfig;
        final BooleanSupplier recoveryPending = durability::recoveryPending;
        //NOTE: the durable limit is created before the mappings, so that a durable-only reader rejected leaks none
        this.pollerFactory = factory((pollerConfig, onClose) -> {
            final DurableLimit durableLimit = durableLimit(pollerConfig);
            return new PollerImpl(
                    queueNameIfNotClosed(),
                    ReaderMappings.create(files, openMode, readableConfigSupplier, recoveryPending, pollerConfig),
                    onClose,
                    durableLimit,
                    lifecycleListener,
                    errorListener);
        });
        this.entryReaderFactory = factory((readerConfig, onClose) -> {
            final DurableLimit durableLimit = durableLimit(readerConfig);
            return new EntryReaderImpl(
                    queueNameIfNotClosed(),
                    ReaderMappings.create(files, openMode, readableConfigSupplier, recoveryPending, readerConfig),
                    onClose,
                    durableLimit,
                    lifecycleListener);
        });
        this.entryIteratorFactory = factory((readerConfig, onClose) -> {
            final DurableLimit durableLimit = durableLimit(readerConfig);
            return new EntryIteratorImpl(
                    queueNameIfNotClosed(),
                    ReaderMappings.create(files, openMode, readableConfigSupplier, recoveryPending, readerConfig),
                    onClose,
                    durableLimit,
                    lifecycleListener);
        });
        this.indexReaderFactory = factory((indReaderConfig, onClose) -> new IndexReaderImpl(
                queueNameIfNotClosed(),
                ReaderMappings.create(files, openMode, readableConfigSupplier, recoveryPending, indReaderConfig),
                onClose,
                durability,
                lifecycleListener
        ));
        if (openMode.accessMode() == AccessMode.READ_ONLY) {
            this.metaFile = null;
            this.appenderFactory = appenderConfig -> {
                throw new IllegalStateException("Cannot open appender in read-only mode for queue '" +
                        queueNameIfNotClosed() + "'");
            };
        } else {
            final QueueConfig writerConfig = effectiveConfig.get();
            this.metaFile = QueueMetaFile.open(files.metaFile(), writerConfig.maxAppenders(), false,
                    lifecycleListener, errorListener);
            this.appenderFactory = factory((appenderConfig, onClose) -> {
                final String queueName = queueNameIfNotClosed();
                final AppenderMappings mappings = AppenderMappings.create(files, metaFile, writerConfig,
                        appenderConfig);
                return new AppenderImpl(queueName, mappings, writerConfig, appenderConfig, onClose, durability,
                        lifecycleListener);
            });
        }
        lifecycleListener.onOpened(this);
    }

    /**
     * The queue as opened.
     *
     * @param config     the config in effect, or null if the queue does not exist yet (lazy read-only only)
     * @param writerLock the writer lock held shared, null in read-only mode
     * @param syncIndex   the last entry kept by the recovery of the queue, to be synced, or {@link Index#NULL}
     * @param pendingTerm the term after which readers wait for a new one, as the queue requires recovery by a
     *                    writer, or {@link QueueRecovery#NO_TERM}
     */
    private record OpenedQueue(QueueConfig config, QueueWriterLock writerLock, long syncIndex, long pendingTerm) {}

    /**
     * Opens or creates the queue as defined by the open mode.
     *
     * @param openMode the open mode
     * @return the queue as opened
     */
    private OpenedQueue openQueue(final OpenMode openMode) {
        if (openMode instanceof ReadOnlyOpenMode readOnlyMode) {
            final QueueLayoutConfig layout = readLayout(readOnlyMode);
            if (layout == null) {
                return new OpenedQueue(null, null, Index.NULL, QueueRecovery.NO_TERM);
            }
            final QueueConfig effective = applyLayout(layout);
            return new OpenedQueue(effective, null, Index.NULL,
                    QueueRecovery.openReader(files, effective, this, errorListener));
        }
        if (openMode instanceof ReadWriteOpenMode readWriteMode) {
            return openWriter(readWriteMode);
        }
        throw new IllegalArgumentException("Unsupported open mode: " + openMode);
    }

    private QueueLayoutConfig readLayout(final ReadOnlyOpenMode openMode) {
        return switch (openMode) {
            case READ_ONLY -> {
                final QueueLayoutConfig existing = QueueMetaFile.readLayout(files);
                if (existing == null) {
                    throw new IllegalArgumentException("Queue does not exist: " +
                            files.directory().getAbsolutePath());
                }
                yield existing;
            }
            case READ_ONLY_LAZY -> QueueMetaFile.readLayout(files);
        };
    }

    /**
     * Opens or creates the queue for writing while holding the open lock exclusively, and takes the writer lock: then
     * {@link QueueRecovery#openWriter} checks the queue, and the first writer prepares it; recreating the queue fails
     * while another writer is alive.
     */
    private OpenedQueue openWriter(final ReadWriteOpenMode openMode) {
        if (openMode == ReadWriteOpenMode.READ_WRITE) {
            if (!files.metaFile().isFile()) {
                throw new IllegalArgumentException("Queue does not exist: " + files.directory().getAbsolutePath());
            }
        } else {
            createQueueDir(files.directory());
        }
        try (final QueueOpenLock ignored = QueueOpenLock.lockExclusively(files.openLockFile())) {
            final QueueWriterLock lock = QueueWriterLock.lock(files.writerLockFile());
            try {
                if (openMode == ReadWriteOpenMode.RECREATE && !lock.exclusive()) {
                    throw new IllegalStateException("Queue '" + files.queueName() + "' cannot be recreated while " +
                            "it is open for writing");
                }
                final QueueConfig effective = applyLayout(QueueMetaFile.openLayout(files, openMode, config));
                final long syncIndex = QueueRecovery.openWriter(files, effective, lock.exclusive(), this,
                        errorListener);
                lock.share();
                return new OpenedQueue(effective, lock, syncIndex, QueueRecovery.NO_TERM);
            } catch (final Throwable t) {
                Closeables.closeOnFailure(lock, t);
                throw t;
            }
        }
    }

    /**
     * Releases the writer lock while holding the open lock exclusively; the last writer ends the term of writing
     * through {@link QueueRecovery#closeLastWriter}. Errors are reported, as closing goes on.
     */
    private void closeWriter() {
        try (final QueueOpenLock ignored = QueueOpenLock.lockExclusively(files.openLockFile());
             final QueueWriterLock lock = writerLock) {
            if (lock.unlockAndTryLast()) {
                QueueRecovery.closeLastWriter(files, effectiveConfig.get(), errorListener);
            }
        } catch (final RuntimeException e) {
            errorListener.onError(this, "Closing the queue for writing failed", e);
        }
    }

    @Override
    public QueueLayoutConfig layout() {
        return effectiveConfig();
    }

    @Override
    public Durability durability() {
        return durability;
    }

    /**
     * Returns the durable limit of a new reader, allocated once per reader; rejects a durable-only reader if the queue
     * exists and does not sync, else a reader of a queue that does not exist yet fails once it reads past the limit
     */
    private DurableLimit durableLimit(final ReaderConfig readerConfig) {
        final boolean durableOnly = readerConfig.durableOnly();
        if (durableOnly) {
            final QueueConfig current = effectiveConfig();
            if (current != null && current.syncMode() != SyncMode.ON) {
                throw new IllegalStateException("Durable-only reader for queue '" + queueNameIfNotClosed() +
                        "', which does not sync");
            }
        }
        return new DurableLimit(durability, durableOnly);
    }

    /** Returns the config in effect for readers, null if the queue does not exist yet or waits for recovery */
    private QueueConfig readableConfig() {
        final QueueConfig cfg = effectiveConfig();
        return cfg == null || durability.recoveryPending() ? null : cfg;
    }

    private QueueConfig effectiveConfig() {
        final QueueConfig cfg = effectiveConfig.get();
        return cfg != null ? cfg : effectiveConfigIfQueueExists();
    }

    /**
     * Reads the layout of a queue opened lazily once it exists, and checks whether readers may read it, before
     * publishing the config, so that readers wait if recovery is pending.
     */
    private QueueConfig effectiveConfigIfQueueExists() {
        final QueueLayoutConfig layout = QueueMetaFile.readLayout(files);
        if (layout == null) {
            return null;
        }
        //NOTE: readers of several threads may read the meta file concurrently, the first to publish its config wins;
        //      each checks the queue first, a pending recovery found by any of them is legitimate when found
        validateStoredLayout(layout);
        final QueueConfig cfg = QueueLayoutConfigs.applyLayout(config, layout);
        final long pendingTerm = QueueRecovery.openReader(files, cfg, this, errorListener);
        if (pendingTerm != QueueRecovery.NO_TERM) {
            durability.awaitNewTerm(pendingTerm);
        }
        if (effectiveConfig.compareAndSet(null, cfg)) {
            warnIfDifferent(layout);
            return cfg;
        }
        return effectiveConfig.get();
    }

    private QueueConfig applyLayout(final QueueLayoutConfig layout) {
        validateStoredLayout(layout);
        warnIfDifferent(layout);
        return QueueLayoutConfigs.applyLayout(config, layout);
    }

    /** Fails for a stored layout that the file system of the queue cannot hold, as of a queue copied there */
    private void validateStoredLayout(final QueueLayoutConfig layout) {
        QueueValidations.validateStoredHugePageLayout(layout, files.directory(),
                FileStores.hugePageSize(files.directory()));
    }

    /**
     * Warns if the queue directory is on a network file system: memory-mapped files are not coherent across hosts, and
     * a host that crashes may leave stale locks on the file server. Not checked for a queue directory that does not
     * exist yet, for instance of a lazy reader.
     */
    private void warnIfOnNetworkFileSystem() {
        if (!files.directory().isDirectory()) {
            return;
        }
        final String type;
        try {
            type = FileStores.type(files.directory());
        } catch (final UncheckedIOException e) {
            //NOTE: a type that cannot be determined is not known to be a network file system
            return;
        }
        if (FileStores.isNetwork(type)) {
            errorListener.onWarning(this, "Queue is on a network file system of type " + type + ": use it from one " +
                    "host only, as memory-mapped files are not coherent across hosts, and a host that crashes may " +
                    "leave stale locks on the file server; see docs/crash-recovery.md");
        }
    }

    private void warnIfDifferent(final QueueLayoutConfig layout) {
        final CharSequence differences = QueueLayoutConfigs.diff(layout, config);
        if (differences != null) {
            errorListener.onWarning(this, "Queue was created with a different layout, using: " + differences);
        }
    }

    /** The file system of the queue decides the layout, so the parent directory must exist also for lazy readers */
    private static void validateParentDirExists(final File directory) {
        if (!directory.isDirectory() && !directory.getAbsoluteFile().getParentFile().isDirectory()) {
            throw new IllegalArgumentException("Parent directory does not exist: " + directory);
        }
    }

    private static void createQueueDir(final File file) {
        //NOTE: a concurrent creator may have created it in the meantime
        if (!file.mkdir() && !file.isDirectory()) {
            throw new IllegalArgumentException("Parent directory does not exist: " + file);
        }
    }

    @FunctionalInterface
    private interface Factory<C, T extends Closeable> {
        T create(C config);
    }

    @FunctionalInterface
    private interface CloseRunnerFactory<C, T extends Closeable> {
        T create(C config, Runnable onClose);
    }

    /** Registration of an open element, which unregisters itself when run */
    private final class Registration implements Runnable {
        /** The thread creating the element, which should close it, reported if the queue closes it instead */
        final Thread creator = Thread.currentThread();
        /** Plain field, published through adding the registration to the registrations queue */
        Closeable closeable;

        @Override
        public void run() {
            registrations.remove(this);
        }
    }

    private <C, T extends Closeable> Factory<C, T> factory(final CloseRunnerFactory<C, T> closeRunnerFactory) {
        requireNonNull(closeRunnerFactory);
        return config -> {
            final Registration registration = new Registration();
            final T closeable = closeRunnerFactory.create(config, registration);
            registration.closeable = closeable;
            registrations.add(registration);
            //NOTE: close() may have missed the registration if it ran concurrently, so we close the element ourselves;
            //      as both register-then-check and set-closed-then-close use volatile accesses, at least one of us
            //      closes it
            if (isClosed()) {
                final IllegalStateException closedException = queueClosedException();
                Closeables.closeOnFailure(closeable, closedException);
                throw closedException;
            }
            return closeable;
        };
    }

    /**
     * Returns the number of open elements registered with this queue, for testing.
     *
     * @return the number of open appenders, pollers, entry readers, entry iterators and index readers
     */
    int openElements() {
        return registrations.size();
    }

    @Override
    public Appender createAppender() {
        return createAppender(config.appenderConfig());
    }

    @Override
    public Appender createAppender(final AppenderConfig config) {
        return appenderFactory.create(config);
    }

    @Override
    public Poller createPoller() {
        return createPoller(config.pollerConfig());
    }

    @Override
    public Poller createPoller(final ReaderConfig config) {
        return pollerFactory.create(config);
    }

    @Override
    public IndexReader createIndexReader() {
        return createIndexReader(config.indexReaderConfig());
    }

    @Override
    public EntryReader createEntryReader() {
        return createEntryReader(config.entryReaderConfig());
    }

    @Override
    public EntryReader createEntryReader(final ReaderConfig config) {
        return entryReaderFactory.create(config);
    }

    @Override
    public EntryIterator createEntryIterator() {
        return createEntryIterator(config.entryIteratorConfig());
    }

    @Override
    public EntryIterator createEntryIterator(final ReaderConfig config) {
        return entryIteratorFactory.create(config);
    }

    @Override
    public IndexReader createIndexReader(final IndexReaderConfig config) {
        return indexReaderFactory.create(config);
    }

    private String queueNameIfNotClosed() {
        if (!isClosed()) {
            return files.queueName();
        }
        throw queueClosedException();
    }

    private IllegalStateException queueClosedException() {
        return new IllegalStateException("Queue '" + files.queueName() + "' is closed");
    }

    @Override
    public boolean isClosed() {
        return closed.get();
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            warnOfOpenElementsOfOtherThreads();
            for (final Registration registration : registrations) {
                closeReportingError(registration.closeable);
            }
            registrations.clear();
            closeReportingError(durability.closer());
            if (writerLock != null) {
                closeWriter();
            }
            if (metaFile != null) {
                closeReportingError(metaFile);
            }
            lifecycleListener.onClosed(this);
        }
    }

    /**
     * Warns of every open element created by another thread, which should have closed it, before closing any of them:
     * closing an element its thread still uses can crash the JVM, and the warnings then hint at the cause.
     */
    private void warnOfOpenElementsOfOtherThreads() {
        final Thread current = Thread.currentThread();
        for (final Registration registration : registrations) {
            if (registration.creator != current) {
                //NOTE: allocates the message, once per element on close only
                errorListener.onWarning(this, "Closing " + registration.closeable +
                        " created by thread " + registration.creator.getName() + " that should have closed it");
            }
        }
    }

    /** Closes a resource of this queue, reporting an error rather than skipping the resources still to close */
    private void closeReportingError(final Closeable resource) {
        try {
            resource.close();
        } catch (final RuntimeException e) {
            errorListener.onError(this, "Closing a queue resource failed", e);
        }
    }

    @Override
    public StringBuilder describeTo(final StringBuilder sb) {
        sb.append("QueueImpl").append(":queue=").append(files.queueName());
        if (openTerm > 0) {
            sb.append("|term=").append(openTerm);
        }
        return sb.append("|closed=").append(isClosed());
    }

    @Override
    public String toString() {
        return Describable.describe(this);
    }
}
