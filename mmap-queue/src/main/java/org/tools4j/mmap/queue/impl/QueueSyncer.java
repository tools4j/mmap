/*
 * The MIT License (MIT)
 *
 * Copyright (c) 2016-2027 tools4j.org (Marco Terzer, Anton Anufriev)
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
import org.tools4j.mmap.core.base.NanoClock;
import org.tools4j.mmap.core.internal.FileChannels;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.DynamicMutableMapping;
import org.tools4j.mmap.mapping.api.Mappings;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.mapping.config.MappingConfig;
import org.tools4j.mmap.mapping.config.MappingStrategyConfig;
import org.tools4j.mmap.queue.api.EntryHeader;
import org.tools4j.mmap.queue.api.Index;
import org.tools4j.mmap.queue.config.QueueConfig;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.core.internal.Validations.validateNotClosed;
import static org.tools4j.mmap.queue.impl.Headers.NULL_HEADER;
import static org.tools4j.mmap.queue.impl.QueueMappingConfigs.headerMappingConfig;
import static org.tools4j.mmap.queue.impl.QueueMappingConfigs.payloadMappingConfig;

/**
 * Syncs the entries of a queue to disk in rounds, and raises the durable index in the {@link QueueSyncFile sync file}
 * once they are on disk. Not thread-safe: rounds are run by one thread, which also closes the syncer, as closing unmaps
 * the mappings a running round uses.
 * <p>
 * A round syncs the entries after the durable index towards the last committed entry, as long as the payload bytes of
 * the round stay below the round limit, so that a round is bounded and publishes its progress, and a requester of a
 * small index does not wait for a long backlog; the caller runs the next round right away if {@link #sync(long)}
 * returns that the round was capped. It syncs the payload of each appender as one range, its entries being contiguous,
 * then the header blocks of the entries, the directory if the round reached a file not synced before, and finally
 * publishes the new durable index: persisted, the sync file synced, then visible.
 * <p>
 * Unless an entry in them is requested, a round defers the active windows, which the appenders are likely still
 * writing: of each appender the aligned window around the payload of its last entry, of
 * {@value org.tools4j.mmap.queue.config.QueueConfigurations#ACTIVE_WINDOW_SIZE_PROPERTY} bytes,
 * and the one of the headers after the last entry; syncing them would write-protect them under the appender, also the
 * pages populated ahead but not yet written, since msync cleans whole page cache folios, and write them again later.
 * A window active in the previous round as well is synced once the
 * {@linkplain org.tools4j.mmap.queue.config.DurabilityConfig#activeWindowSyncIntervalNanos() active window sync
 * interval} has passed since such windows were last synced, all of them in the same round, so that entries are
 * durable after one round more at the latest. The durable index
 * stops before the first deferred entry, while the pages before the deferred ones are synced all the same, writing
 * them behind.
 * <p>
 * A sync failing with an I/O error sets the failed flag in the sync file, which stops all syncers of the queue, in any
 * process, until the queue is repaired: after a failed sync, the operating system may report later syncs as successful
 * although the data did not reach the disk.
 * <p>
 * Warns when syncing falls behind, and when it caught up again. Syncing that is busy, its rounds capped one after the
 * other, is not behind as long as it syncs entries as fast as they are appended: it falls behind once entries are
 * appended faster than they are synced for {@linkplain #BEHIND_NANOS a while}, both rates being exponential moving
 * averages over the rounds of the busy period, and the backlog grew meanwhile. At most one such warning per quiet
 * period, the next one counting the times it fell behind without a warning in between. It also warns when syncing lags
 * behind while busy: when the entries committed at the start of a batch are not synced after the max sync lag, stating
 * the time they take, projected from the progress of the batch so far; at most once per quiet period likewise. And
 * it warns when a single round stalled, taking longer than the max sync round time, after the round; also at most
 * once per quiet period.
 * <p>
 * Allocates mappings when it first syncs the header and the payload of an appender, and when a round reaches a rolled
 * file, which is opened then, and nothing in other rounds; the warning message is built in a string builder allocated
 * on creation.
 */
final class QueueSyncer implements Closeable, Describable {
    /** The payload bytes after which a round stops: 64 MB */
    static final long ROUND_LIMIT = 64L << 20;
    /** The time constant of the moving averages of the append and sync rates: 1 second */
    static final long RATE_TIME_CONSTANT_NANOS = TimeUnit.SECONDS.toNanos(1);
    /** The time during which entries are appended faster than they are synced that counts as falling behind: 5 seconds */
    static final long BEHIND_NANOS = TimeUnit.SECONDS.toNanos(5);
    /** The minimum time between two warnings that syncing falls or lags behind: 60 seconds */
    static final long WARNING_QUIET_PERIOD_NANOS = TimeUnit.SECONDS.toNanos(60);

    private final QueueFiles files;
    private final QueueSyncFile syncFile;
    private final SyncMappings mappings;
    private final Round round;
    private final ActiveWindows activeWindows;
    private final Backlog backlog;
    private final NanoClock clock;
    private long durableIndex;
    private long scannedIndex;
    private boolean closed;

    /**
     * Creates a syncer of the given queue, whose sync file exists.
     *
     * @param files         the files of the queue
     * @param config        the configuration of the queue, with its layout and the lifecycle listener of the sync file
     * @param activeWindowSyncIntervalNanos the interval after which windows still being written are synced, see
     *              {@link org.tools4j.mmap.queue.config.DurabilityConfig#activeWindowSyncIntervalNanos()}
     * @param maxSyncLagNanos the max sync lag, see {@link org.tools4j.mmap.queue.config.DurabilityConfig#maxSyncLagNanos()},
     *                        zero to not warn of lagging behind
     * @param maxSyncRoundTimeNanos the max sync round time, see
     *                              {@link org.tools4j.mmap.queue.config.DurabilityConfig#maxSyncRoundTimeNanos()}, zero
     *                              to not warn of stalled rounds
     * @param errorListener the listener warned when syncing falls or lags behind, also the error listener of the sync
     *                      file
     * @param roundLimit    the payload bytes after which a round stops, {@link #ROUND_LIMIT} unless testing
     * @param activeWindowSize the size of the aligned windows deferred while being written, see
     *                         {@link org.tools4j.mmap.queue.config.QueueConfigurations#defaultActiveWindowSize()}
     * @param nanoClock     the clock timing rounds and warnings
     */
    QueueSyncer(final QueueFiles files, final QueueConfig config, final long activeWindowSyncIntervalNanos,
                final long maxSyncLagNanos, final long maxSyncRoundTimeNanos, final ErrorListener errorListener,
                final long roundLimit, final long activeWindowSize, final NanoClock nanoClock) {
        this.files = requireNonNull(files);
        this.round = new Round(roundLimit, activeWindowSize);
        this.activeWindows = new ActiveWindows(activeWindowSyncIntervalNanos, nanoClock.nanoTime());
        this.backlog = new Backlog(this, errorListener, nanoClock, maxSyncLagNanos, maxSyncRoundTimeNanos);
        this.clock = nanoClock;
        this.mappings = new SyncMappings(files, config);
        this.syncFile = QueueSyncFile.open(files.syncFile(), AccessMode.READ_WRITE, config.lifecycleListener(),
                errorListener);
        this.durableIndex = syncFile.persistedIndex();
        this.scannedIndex = durableIndex;
    }

    /**
     * Returns the visible durable index: entries up to it are on disk.
     *
     * @return the durable index, {@link Index#NULL} if no entry is durable
     */
    long durableIndex() {
        return syncFile.visibleIndex();
    }

    /**
     * Returns the last entry the last round scanned, or found durable; after a round that was not capped, the last
     * entry that was committed when it scanned the headers, also if the round deferred it.
     *
     * @return the last scanned index, {@link Index#NULL} if none
     */
    long scannedIndex() {
        return scannedIndex;
    }

    /**
     * Returns true if an entry after the given index is committed, reading its header with volatile semantics, so that
     * an entry committed before a requester read the requested index is seen after the requested index was lowered.
     *
     * @param index the index after which an entry is looked for
     * @return true if the entry after the given index is committed
     */
    boolean committedAfter(final long index) {
        final DynamicMutableMapping header = mappings.header();
        return header != null && header.moveToExisting(Headers.headerPositionForIndex(index + 1), Headers.HEADER_LENGTH)
                && header.buffer().getLongVolatile(0) != NULL_HEADER;
    }

    /**
     * Runs a sync round towards the last committed entry, as far as the round limit allows, deferring the active
     * windows unless the requested index is in them, and publishes the new {@linkplain #durableIndex() durable index}.
     *
     * @param requestedIndex the index up to which entries are synced in full, active windows included,
     *                       {@link Long#MAX_VALUE} to defer no window
     * @return true if the round was capped by the round limit before the last committed entry, so that the next round
     *         should follow right away
     * @throws UncheckedIOException if this or an earlier sync of the queue failed
     * @throws IllegalStateException if this syncer is closed
     */
    boolean sync(final long requestedIndex) {
        validateNotClosed(this);
        if (syncFile.failed()) {
            throw new UncheckedIOException(new IOException("A sync of queue '" + files.queueName() + "' failed: " +
                    "its entries are synced no more until it is repaired"));
        }
        durableIndex = Math.max(durableIndex, syncFile.persistedIndex());
        scannedIndex = Math.max(scannedIndex, durableIndex);
        final DynamicMutableMapping header = mappings.header();
        if (header == null) {
            return false;
        }
        final Round scanned = scan(header, durableIndex + 1);
        scannedIndex = scanned.lastIndex();
        final long scannedNanos = clock.nanoTime();
        backlog.roundScanned(scanned, scannedNanos);
        if (scanned.isEmpty()) {
            return false;
        }
        final Round deferred = activeWindows.defer(scanned, requestedIndex, scannedNanos);
        final long durable = deferred.durableLastIndex();
        try {
            boolean newFile = false;
            for (int i = 0; i < deferred.appenders(); i++) {
                final int appenderId = deferred.appenderId(i);
                newFile |= mappings.syncPayload(appenderId, deferred.firstPosition(appenderId),
                        deferred.lastPosition(appenderId), deferred.payloadSyncEnd(appenderId));
            }
            if (deferred.headerSyncLastIndex() >= deferred.firstIndex()) {
                newFile |= mappings.syncHeaders(deferred.firstIndex(), deferred.headerSyncLastIndex());
            }
            if (newFile) {
                FileChannels.forceDirectory(files.headerFile().getAbsoluteFile().getParentFile());
            }
            if (durable >= deferred.firstIndex()) {
                syncFile.persist(durable);
                syncFile.sync();
            }
        } catch (final UncheckedIOException e) {
            fail(e);
            throw e;
        }
        if (durable >= deferred.firstIndex()) {
            syncFile.publish(durable);
            durableIndex = durable;
        }
        backlog.roundSynced(deferred);
        return deferred.capped();
    }

    /**
     * Scans the headers from the given index, collecting the appenders of the round and their payload ranges until the
     * round limit, and searches the last committed entry if the round is capped; returns the round
     */
    private Round scan(final DynamicMutableMapping header, final long firstIndex) {
        final Round result = round.start(firstIndex);
        long index = firstIndex;
        long hdr;
        while ((hdr = Headers.probeHeader(header, index)) != NULL_HEADER) {
            if (result.full()) {
                return result.end(Headers.binarySearchLastIndexFromNonEmpty(header, index));
            }
            result.add(Headers.appenderId(hdr), Headers.payloadPosition(hdr));
            index++;
        }
        return result.end(result.lastIndex());
    }

    private void fail(final UncheckedIOException failure) {
        syncFile.markFailed();
        try {
            syncFile.sync();
        } catch (final RuntimeException e) {
            failure.addSuppressed(e);
        }
    }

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
        mappings.close();
        syncFile.close();
    }

    @Override
    public StringBuilder describeTo(final StringBuilder sb) {
        return sb.append("QueueSyncer")
                .append(":queue=").append(files.queueName())
                .append("|durableIndex=").append(durableIndex);
    }

    @Override
    public String toString() {
        return Describable.describe(this);
    }

    /**
     * The indices of a round, and its appenders with the first and last payload position of their entries in it, the
     * first of their entries reaching into the window of their last one, and what of it is synced once
     * {@linkplain ActiveWindows#defer(Round, long, long) deferred}; one instance reused for every round
     */
    private static final class Round {
        /** The payload sync end of an appender whose payload is synced to the end of its last entry */
        static final long LAST_ENTRY_END = -1;
        private final int[] appenderIds = new int[Headers.MAX_APPENDERS];
        private final boolean[] inRound = new boolean[Headers.MAX_APPENDERS];
        private final long[] firstPositions = new long[Headers.MAX_APPENDERS];
        private final long[] lastPositions = new long[Headers.MAX_APPENDERS];
        private final long[] lastIndices = new long[Headers.MAX_APPENDERS];
        private final long[] activeFirstIndices = new long[Headers.MAX_APPENDERS];
        private final long[] payloadSyncEnds = new long[Headers.MAX_APPENDERS];
        private final long limit;
        private final long windowSize;
        private int appenders;
        private long bytes;
        private long firstIndex;
        private long lastIndex;
        private long lastCommittedIndex;
        private long headerSyncLastIndex;
        private long durableLastIndex;

        Round(final long limit, final long windowSize) {
            assert windowSize >= Headers.BIJECTION_BLOCK_SIZE * Headers.HEADER_LENGTH && Long.bitCount(windowSize) == 1;
            this.limit = limit;
            this.windowSize = windowSize;
        }

        /** Starts a new round at the given index, without entries */
        Round start(final long index) {
            for (int i = 0; i < appenders; i++) {
                inRound[appenderIds[i]] = false;
            }
            appenders = 0;
            bytes = 0;
            firstIndex = index;
            lastIndex = index - 1;
            lastCommittedIndex = lastIndex;
            return this;
        }

        /** Ends the round, capped by the round limit if the given last committed entry is after its last entry */
        Round end(final long lastCommitted) {
            lastCommittedIndex = lastCommitted;
            headerSyncLastIndex = lastIndex;
            durableLastIndex = lastIndex;
            return this;
        }

        /**
         * Returns true if the payload bytes of the round reached the limit; a round with no entry is never full, so that
         * every round makes progress
         */
        boolean full() {
            return !isEmpty() && bytes >= limit;
        }

        /**
         * Adds the entry after the last one to the round, counting the payload bytes from the previous entry of the
         * appender to this one; the length of the last entry of an appender is not counted, as it is only known once its
         * payload is mapped
         */
        void add(final int appenderId, final long position) {
            final long index = lastIndex + 1;
            if (inRound[appenderId]) {
                bytes += position - lastPositions[appenderId];
                if (window(position) != window(lastPositions[appenderId])) {
                    //NOTE: the previous entry may reach into the window, unless this one starts it
                    activeFirstIndices[appenderId] = position == window(position) ? index : lastIndices[appenderId];
                }
            } else {
                inRound[appenderId] = true;
                appenderIds[appenders++] = appenderId;
                firstPositions[appenderId] = position;
                activeFirstIndices[appenderId] = index;
                payloadSyncEnds[appenderId] = LAST_ENTRY_END;
            }
            lastPositions[appenderId] = position;
            lastIndices[appenderId] = index;
            lastIndex = index;
        }

        private long window(final long position) {
            return position & -windowSize;
        }

        /** Returns the start of the payload window of the last entry of the appender */
        long activeWindow(final int appenderId) {
            return window(lastPositions[appenderId]);
        }

        /** Returns the first index of the header window of the entry after the last one */
        long activeHeaderWindow() {
            return (lastIndex + 1) & -(windowSize / Headers.HEADER_LENGTH);
        }

        /** Returns the last index before the active payload window of the appender */
        long lastIndexBeforeActiveWindow(final int appenderId) {
            return activeFirstIndices[appenderId] - 1;
        }

        /** Syncs the payload of the appender up to its active window, the durable index stopping before it */
        void deferPayload(final int appenderId) {
            payloadSyncEnds[appenderId] = activeWindow(appenderId);
            durableLastIndex = Math.min(durableLastIndex, lastIndexBeforeActiveWindow(appenderId));
        }

        /** Syncs the headers up to the active window, the durable index stopping before it */
        void deferHeaders() {
            headerSyncLastIndex = Math.min(headerSyncLastIndex, activeHeaderWindow() - 1);
            durableLastIndex = Math.min(durableLastIndex, headerSyncLastIndex);
        }

        /** Returns the payload position to sync the appender to, or {@link #LAST_ENTRY_END} */
        long payloadSyncEnd(final int appenderId) {
            return payloadSyncEnds[appenderId];
        }

        long headerSyncLastIndex() {
            return headerSyncLastIndex;
        }

        /** Returns the last index the round makes durable, before the first deferred entry */
        long durableLastIndex() {
            return durableLastIndex;
        }

        int appenders() {
            return appenders;
        }

        int appenderId(final int appenderIndex) {
            return appenderIds[appenderIndex];
        }

        long firstPosition(final int appenderId) {
            return firstPositions[appenderId];
        }

        long lastPosition(final int appenderId) {
            return lastPositions[appenderId];
        }

        long firstIndex() {
            return firstIndex;
        }

        long lastIndex() {
            return lastIndex;
        }

        boolean isEmpty() {
            return lastIndex < firstIndex;
        }

        /** Returns the last entry committed when the round was scanned, after its last entry if it is capped */
        long lastCommittedIndex() {
            return lastCommittedIndex;
        }

        boolean capped() {
            return lastCommittedIndex > lastIndex;
        }

        /**
         * Returns the payload bytes per entry of the round, or zero if unknown, as only the entries of an appender
         * followed by another one of it in the round are counted
         */
        long bytesPerEntry() {
            final long counted = lastIndex - firstIndex + 1 - appenders;
            return counted > 0 ? bytes / counted : 0;
        }
    }

    /**
     * The active windows of the last round, the payload window of each appender and the header window, so that a
     * window active in the previous round as well is synced once the sync interval has passed since such windows were
     * last synced, all of them in the same round
     */
    private static final class ActiveWindows {
        private static final long NONE = -1;
        private final long syncIntervalNanos;
        private final long[] payloadWindows = new long[Headers.MAX_APPENDERS];
        private long headerWindow = NONE;
        private long lastSyncNanos;

        ActiveWindows(final long syncIntervalNanos, final long startNanos) {
            QueueValidations.validateActiveWindowSyncInterval(syncIntervalNanos);
            this.syncIntervalNanos = syncIntervalNanos;
            this.lastSyncNanos = startNanos;
            Arrays.fill(payloadWindows, NONE);
        }

        /**
         * Defers the active windows of the round, those active in the previous round as well until the sync interval
         * has passed since they were last synced, and none if the requested index is in them; returns the round
         */
        Round defer(final Round round, final long requestedIndex, final long now) {
            final boolean deferLasting = now - lastSyncNanos < syncIntervalNanos;
            if (!deferLasting) {
                lastSyncNanos = now;
            }
            final long window = round.activeHeaderWindow();
            final boolean deferHeaders = deferLasting || window != headerWindow;
            long durable = deferHeaders ? window - 1 : round.lastIndex();
            for (int i = 0; i < round.appenders(); i++) {
                final int appenderId = round.appenderId(i);
                if (deferPayload(round, appenderId, deferLasting)) {
                    durable = Math.min(durable, round.lastIndexBeforeActiveWindow(appenderId));
                }
            }
            final boolean defer = requestedIndex <= durable;
            for (int i = 0; i < round.appenders(); i++) {
                final int appenderId = round.appenderId(i);
                if (defer && deferPayload(round, appenderId, deferLasting)) {
                    round.deferPayload(appenderId);
                }
                payloadWindows[appenderId] = round.activeWindow(appenderId);
            }
            if (defer && deferHeaders) {
                round.deferHeaders();
            }
            headerWindow = window;
            return round;
        }

        private boolean deferPayload(final Round round, final int appenderId, final boolean deferLasting) {
            return deferLasting || round.activeWindow(appenderId) != payloadWindows[appenderId];
        }
    }

    /**
     * The header and payload mappings syncing the queue files, created when first needed, tracking the last file of
     * each that was synced, so that the directory is synced when a round reaches a new file
     */
    private static final class SyncMappings {
        private static final long NO_FILE = -1;
        private final QueueFiles files;
        private final MappingConfig headerConfig;
        private final MappingConfig payloadConfig;
        private final long maxHeaderFileSize;
        private final long maxPayloadFileSize;
        private final DynamicMutableMapping[] payloads = new DynamicMutableMapping[Headers.MAX_APPENDERS];
        private final long[] lastPayloadFiles = new long[Headers.MAX_APPENDERS];
        private DynamicMutableMapping header;
        private long lastHeaderFile = NO_FILE;

        SyncMappings(final QueueFiles files, final QueueConfig config) {
            this.files = files;
            this.headerConfig = headerMappingConfig(config, MappingStrategyConfig.getDefaultSync(),
                    config.appenderConfig().maxOpenHeaderFiles(), 0, false);
            this.payloadConfig = payloadMappingConfig(config, MappingStrategyConfig.getDefaultSync(),
                    config.appenderConfig().maxOpenPayloadFiles(), 0, false);
            this.maxHeaderFileSize = config.rollHeaderFile() ? config.maxHeaderFileSize() : Long.MAX_VALUE;
            this.maxPayloadFileSize = config.rollPayloadFiles() ? config.maxPayloadFileSize() : Long.MAX_VALUE;
            Arrays.fill(lastPayloadFiles, NO_FILE);
        }

        /** Returns the header mapping, null until the first header file exists */
        DynamicMutableMapping header() {
            if (header == null && files.firstHeaderFile(headerConfig.rollFiles()).exists()) {
                header = Mappings.dynamicMutableMapping(files.headerFile(), OpenMode.READ_WRITE, headerConfig);
            }
            return header;
        }

        /**
         * Syncs the payload of an appender from the first position to the given end, or to the end of the entry at the
         * last if {@link Round#LAST_ENTRY_END}; returns true if it reached a file not synced before
         */
        boolean syncPayload(final int appenderId, final long first, final long last, final long syncEnd) {
            final DynamicMutableMapping payload = payload(appenderId);
            final long end = syncEnd == Round.LAST_ENTRY_END ? entryEnd(payload, appenderId, last) : syncEnd;
            if (end <= first) {
                return false;
            }
            payload.sync(first, end - first);
            final long file = (end - 1) / maxPayloadFileSize;
            if (file > lastPayloadFiles[appenderId]) {
                lastPayloadFiles[appenderId] = file;
                return true;
            }
            return false;
        }

        private long entryEnd(final DynamicMutableMapping payload, final int appenderId, final long position) {
            if (!payload.moveToExisting(position, EntryHeader.HEADER_LENGTH)) {
                throw new IllegalStateException("Payload of entry at position " + position + " of appender " +
                        appenderId + " does not exist in queue '" + files.queueName() + "'");
            }
            final int length = Math.max(0, payload.buffer().getInt(EntryHeaderFlyweight.OFFSET_LENGTH));
            return Headers.nextPayloadPosition(position, EntryHeader.HEADER_LENGTH + length);
        }

        /** Syncs the header blocks of the given indices; returns true if they reached a file not synced before */
        boolean syncHeaders(final long firstIndex, final long lastIndex) {
            final long blockLength = (long) Headers.BIJECTION_BLOCK_SIZE * Headers.HEADER_LENGTH;
            final long start = Headers.headerPositionForIndex(firstIndex) / blockLength * blockLength;
            final long end = (Headers.headerPositionForIndex(lastIndex) / blockLength + 1) * blockLength;
            header.sync(start, end - start);
            final long file = (end - 1) / maxHeaderFileSize;
            if (file > lastHeaderFile) {
                lastHeaderFile = file;
                return true;
            }
            return false;
        }

        private DynamicMutableMapping payload(final int appenderId) {
            DynamicMutableMapping payload = payloads[appenderId];
            if (payload == null) {
                payload = Mappings.dynamicMutableMapping(files.payloadFile(appenderId), OpenMode.READ_WRITE,
                        payloadConfig);
                payloads[appenderId] = payload;
            }
            return payload;
        }

        void close() {
            if (header != null) {
                header.close();
            }
            for (final DynamicMutableMapping payload : payloads) {
                if (payload != null) {
                    payload.close();
                }
            }
        }
    }

    /**
     * Tracks the busy periods of syncing, in which rounds are capped one after the other, warning when syncing falls
     * or lags behind in them, and when it caught up again after a warning.
     * <p>
     * Falling behind: the rates at which entries are appended and synced are exponential moving averages with time
     * constant {@link #RATE_TIME_CONSTANT_NANOS}, weighted by the time between rounds; entries appended faster than
     * synced for {@link #BEHIND_NANOS}, the backlog having grown meanwhile, means falling behind. The rates are counted
     * in entries, and converted to bytes for the warning with the bytes per entry of the last round that measured them.
     * <p>
     * Lagging behind: the busy period is measured in batches, the first starting with the first capped round, each
     * holding the entries committed at its start and the next one starting once they are synced; a batch not synced
     * after the max sync lag means lagging behind, checked in each round, also in the one ending the busy period. The
     * warning states the time the batch takes, projected from its progress: the elapsed time multiplied by the
     * entries of the batch over those synced so far.
     * <p>
     * Stalling: a round taking longer than the max sync round time, from its scan to publishing the durable index,
     * checked after the round, as the round blocks the syncer while it runs.
     */
    private static final class Backlog {
        private static final long NONE = -1;
        private final Describable source;
        private final ErrorListener errorListener;
        private final NanoClock nanoClock;
        private final long maxSyncLagNanos;
        private final long maxSyncRoundTimeNanos;
        private final StringBuilder warning = new StringBuilder(256);
        private final Sample previous = new Sample();
        private final Batch batch = new Batch();
        private final Rates rates = new Rates();
        private final Alert fallingBehind;
        private final Alert laggingBehind;
        private final Alert stalling;
        private long bytesPerEntry;
        private long roundStartNanos;
        private long fasterSinceNanos = NONE;
        private long backlogWhenFaster;
        private boolean busyWarned;

        Backlog(final Describable source,
                final ErrorListener errorListener,
                final NanoClock nanoClock,
                final long maxSyncLagNanos,
                final long maxSyncRoundTimeNanos) {
            this.source = source;
            this.errorListener = requireNonNull(errorListener);
            this.nanoClock = requireNonNull(nanoClock);
            this.maxSyncLagNanos = maxSyncLagNanos;
            this.maxSyncRoundTimeNanos = maxSyncRoundTimeNanos;
            final long now = nanoClock.nanoTime();
            this.fallingBehind = new Alert(now);
            this.laggingBehind = new Alert(now);
            this.stalling = new Alert(now);
        }

        /**
         * Counts a round scanned at the given time, starting its time: capped, it updates the busy period, else it ends
         * the busy period
         */
        void roundScanned(final Round scanned, final long now) {
            roundStartNanos = now;
            final long durable = scanned.firstIndex() - 1;
            final long committed = scanned.lastCommittedIndex();
            if (!scanned.capped()) {
                checkLag(now, durable);
                caughtUp();
                previous.clear();
                return;
            }
            final long bytes = scanned.bytesPerEntry();
            if (bytes > 0) {
                bytesPerEntry = bytes;
            }
            if (batch.syncedBy(durable)) {
                laggingBehind.ended();
                batch.start(now, durable, committed);
            } else {
                checkLag(now, durable);
            }
            final long elapsedNanos = now - previous.nanos;
            if (!previous.isSet() || elapsedNanos <= 0) {
                previous.set(now, durable, committed);
                return;
            }
            rates.update(committed - previous.committed, durable - previous.durable, elapsedNanos);
            previous.set(now, durable, committed);
            if (rates.appendingFaster()) {
                appendingFaster(now, committed - durable);
            } else {
                endFaster();
            }
        }

        /** Checks the time of a synced round, from its scan to publishing the durable index, warning if it stalled */
        void roundSynced(final Round synced) {
            if (maxSyncRoundTimeNanos == 0) {
                return;
            }
            final long now = nanoClock.nanoTime();
            final long roundNanos = now - roundStartNanos;
            if (roundNanos <= maxSyncRoundTimeNanos) {
                stalling.ended();
                return;
            }
            final int timesNotWarned = stalling.dueWarning(now);
            if (timesNotWarned != Alert.NOT_DUE) {
                final long bytes = synced.bytesPerEntry();
                if (bytes > 0) {
                    bytesPerEntry = bytes;
                }
                errorListener.onWarning(source, stalledMessage(roundNanos,
                        synced.lastIndex() - synced.firstIndex() + 1, timesNotWarned));
                busyWarned = true;
            }
        }

        private void checkLag(final long now, final long durable) {
            if (maxSyncLagNanos == 0 || batch.syncedBy(durable)) {
                return;
            }
            final long elapsedNanos = now - batch.startNanos();
            if (elapsedNanos <= maxSyncLagNanos) {
                return;
            }
            final long projectedNanos = batch.projectedNanos(elapsedNanos, durable);
            final int timesNotWarned = laggingBehind.dueWarning(now);
            if (timesNotWarned != Alert.NOT_DUE) {
                errorListener.onWarning(source, laggedBehindMessage(elapsedNanos, projectedNanos,
                        batch.syncRate(elapsedNanos, durable), timesNotWarned));
                busyWarned = true;
            }
        }

        private void appendingFaster(final long now, final long backlog) {
            if (fasterSinceNanos == NONE) {
                fasterSinceNanos = now;
                backlogWhenFaster = backlog;
                return;
            }
            if (now - fasterSinceNanos < BEHIND_NANOS || backlog <= backlogWhenFaster) {
                return;
            }
            final int timesNotWarned = fallingBehind.dueWarning(now);
            if (timesNotWarned != Alert.NOT_DUE) {
                errorListener.onWarning(source, fallenBehindMessage(now - fasterSinceNanos, backlog, timesNotWarned));
                busyWarned = true;
            }
        }

        private void endFaster() {
            fasterSinceNanos = NONE;
            fallingBehind.ended();
        }

        private void caughtUp() {
            endFaster();
            laggingBehind.ended();
            rates.reset();
            batch.clear();
            if (busyWarned) {
                errorListener.onWarning(source, caughtUpMessage());
                busyWarned = false;
            }
        }

        private CharSequence fallenBehindMessage(final long behindNanos, final long backlog, final int timesNotWarned) {
            warning.setLength(0);
            warning.append("Syncing falls behind: for ");
            appendDuration(behindNanos);
            warning.append(", entries were appended at about ");
            appendRate(rates.appendRate());
            warning.append(" and synced at about ");
            appendRate(rates.syncRate());
            warning.append("; ");
            appendEntries(backlog);
            warning.append(" are not synced; the disk syncs slower than entries are appended");
            appendTimesNotWarned("fell behind", timesNotWarned);
            return warning;
        }

        private CharSequence laggedBehindMessage(final long elapsedNanos,
                                                 final long projectedNanos,
                                                 final long syncRate,
                                                 final int timesNotWarned) {
            warning.setLength(0);
            warning.append("Syncing lags behind: the backlog of ");
            appendDuration(elapsedNanos);
            warning.append(" ago, ");
            appendEntries(batch.entries());
            warning.append(", is not synced yet; at about ");
            appendRate(syncRate);
            warning.append(" it takes about ");
            appendDuration(projectedNanos);
            warning.append(", longer than the max sync lag of ");
            appendDuration(maxSyncLagNanos);
            warning.append("; the disk syncs the appended entries too slowly");
            appendTimesNotWarned("lagged behind", timesNotWarned);
            return warning;
        }

        private CharSequence stalledMessage(final long roundNanos, final long entries, final int timesNotWarned) {
            warning.setLength(0);
            warning.append("Syncing stalled: a sync round of ");
            appendEntries(entries);
            warning.append(" took ");
            appendDuration(roundNanos);
            warning.append(", longer than the max sync round time of ");
            appendDuration(maxSyncRoundTimeNanos);
            warning.append("; the disk or file system stalled or syncs slowly");
            appendTimesNotWarned("stalled", timesNotWarned);
            return warning;
        }

        private void appendTimesNotWarned(final String verb, final int timesNotWarned) {
            if (timesNotWarned > 0) {
                warning.append(" (").append(verb).append(' ').append(timesNotWarned)
                        .append(timesNotWarned == 1 ? " more time" : " more times")
                        .append(" since the last warning)");
            }
        }

        /** Appends the given duration in whole seconds, or in milliseconds if shorter than a second */
        private void appendDuration(final long nanos) {
            if (nanos >= TimeUnit.SECONDS.toNanos(1)) {
                warning.append(TimeUnit.NANOSECONDS.toSeconds(nanos)).append(" s");
            } else {
                warning.append(TimeUnit.NANOSECONDS.toMillis(nanos)).append(" ms");
            }
        }

        /**
         * Appends the given number of entries, followed by their approximate size in parentheses if the bytes per entry
         * are known
         */
        private void appendEntries(final long entries) {
            warning.append(entries).append(entries == 1 ? " entry" : " entries");
            if (bytesPerEntry > 0) {
                warning.append(" (about ");
                appendBytes(entries * bytesPerEntry);
                warning.append(')');
            }
        }

        /** Appends the given entries per second in bytes per second, or in entries if the bytes per entry are unknown */
        private void appendRate(final long entriesPerSecond) {
            if (bytesPerEntry == 0) {
                warning.append(entriesPerSecond).append(entriesPerSecond == 1 ? " entry/s" : " entries/s");
                return;
            }
            appendBytes(entriesPerSecond * bytesPerEntry);
            warning.append("/s");
        }

        private void appendBytes(final long bytes) {
            if (bytes >= 10L << 30) {
                warning.append(bytes >> 30).append(" GB");
            } else if (bytes >= 10L << 20) {
                warning.append(bytes >> 20).append(" MB");
            } else if (bytes >= 10L << 10) {
                warning.append(bytes >> 10).append(" KB");
            } else {
                warning.append(bytes).append(" bytes");
            }
        }

        private CharSequence caughtUpMessage() {
            return "Syncing caught up: all committed entries are synced";
        }
    }

    /**
     * A condition warned of at most once per quiet period: when it starts holding, or later while it still holds;
     * counts the times it held without a warning
     */
    private static final class Alert {
        static final int NOT_DUE = -1;
        private long nextWarningNanos;
        private boolean holds;
        private boolean warned;
        private int timesNotWarned;

        Alert(final long nowNanos) {
            this.nextWarningNanos = nowNanos;
        }

        /**
         * Notes that the condition holds; returns the times it held without a warning before if a warning is due now,
         * else {@link #NOT_DUE}
         */
        int dueWarning(final long now) {
            holds = true;
            if (warned || now - nextWarningNanos < 0) {
                return NOT_DUE;
            }
            warned = true;
            nextWarningNanos = now + WARNING_QUIET_PERIOD_NANOS;
            final int notWarned = timesNotWarned;
            timesNotWarned = 0;
            return notWarned;
        }

        /** Notes that the condition no longer holds */
        void ended() {
            if (holds && !warned) {
                timesNotWarned++;
            }
            holds = false;
            warned = false;
        }
    }

    /**
     * The entries committed at the start of a batch of a busy period, and the time and durable index then, from which
     * the time the batch takes is projected; one instance reused for every batch
     */
    private static final class Batch {
        private long startNanos;
        private long startDurable;
        private long lastCommitted = Long.MIN_VALUE;

        void start(final long nanos, final long durableIndex, final long committedIndex) {
            startNanos = nanos;
            startDurable = durableIndex;
            lastCommitted = committedIndex;
        }

        /** Ends the batch, so that the next one starts with the next check */
        void clear() {
            lastCommitted = Long.MIN_VALUE;
        }

        boolean syncedBy(final long durableIndex) {
            return durableIndex >= lastCommitted;
        }

        long startNanos() {
            return startNanos;
        }

        long entries() {
            return lastCommitted - startDurable;
        }

        /**
         * Returns the time the batch takes, projected from the given elapsed time and durable index: the elapsed time
         * multiplied by the entries of the batch over those synced so far, computed in double as the product may
         * exceed a long; {@link Long#MAX_VALUE} if none is synced yet
         */
        long projectedNanos(final long elapsedNanos, final long durableIndex) {
            final long synced = durableIndex - startDurable;
            return synced > 0 ? (long) ((double) elapsedNanos * entries() / synced) : Long.MAX_VALUE;
        }

        /** Returns the entries synced per second in the batch so far */
        long syncRate(final long elapsedNanos, final long durableIndex) {
            return Math.round((durableIndex - startDurable) * (double) TimeUnit.SECONDS.toNanos(1) / elapsedNanos);
        }
    }

    /**
     * The durable and last committed index when a round was scanned; unset outside of busy periods, so that the first
     * capped round only sets it, and no rate spans the time before the busy period, counting the entries appended then
     * as appended in the first round
     */
    private static final class Sample {
        private long nanos;
        private long durable;
        private long committed;

        Sample() {
            clear();
        }

        void clear() {
            durable = Index.NULL;
            committed = Index.NULL - 1;
        }

        boolean isSet() {
            return committed >= durable;
        }

        void set(final long time, final long durableIndex, final long committedIndex) {
            nanos = time;
            durable = durableIndex;
            committed = committedIndex;
        }
    }

    /**
     * The rates at which entries are appended and synced in a busy period, in entries per second, as exponential
     * moving averages weighted by the time between rounds
     */
    private static final class Rates {
        private double appendRate = Double.NaN;
        private double syncRate = Double.NaN;

        void reset() {
            appendRate = Double.NaN;
            syncRate = Double.NaN;
        }

        void update(final long appended, final long synced, final long elapsedNanos) {
            final double nanosPerSecond = TimeUnit.SECONDS.toNanos(1);
            final double appending = appended * nanosPerSecond / elapsedNanos;
            final double syncing = synced * nanosPerSecond / elapsedNanos;
            if (Double.isNaN(appendRate)) {
                appendRate = appending;
                syncRate = syncing;
                return;
            }
            final double weight = 1 - Math.exp(-(double) elapsedNanos / RATE_TIME_CONSTANT_NANOS);
            appendRate += weight * (appending - appendRate);
            syncRate += weight * (syncing - syncRate);
        }

        boolean appendingFaster() {
            return appendRate > syncRate;
        }

        long appendRate() {
            return Math.round(appendRate);
        }

        long syncRate() {
            return Math.round(syncRate);
        }
    }
}
