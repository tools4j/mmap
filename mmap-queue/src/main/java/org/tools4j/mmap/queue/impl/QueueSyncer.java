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
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;
import org.tools4j.mmap.core.internal.FileChannels;
import org.tools4j.mmap.mapping.api.DynamicMutableMapping;
import org.tools4j.mmap.mapping.api.FixedMutableMapping;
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
import java.util.function.LongSupplier;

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
 * small index does not wait for a long backlog; the caller runs the next round right away if {@link #sync()} returns
 * that the round was capped. It syncs the payload of each appender as one range, its entries being contiguous, then
 * the header blocks of the entries, the directory if the round reached a file not synced before, and finally publishes
 * the new durable index: persisted, the sync file synced, then visible.
 * <p>
 * A sync failing with an I/O error sets the failed flag in the sync file, which stops all syncers of the queue, in any
 * process, until the queue is repaired: after a failed sync, the operating system may report later syncs as successful
 * although the data did not reach the disk.
 * <p>
 * Warns when syncing falls behind, after several capped rounds in a row, and when it caught up again; at most one such
 * pair per quiet period, the next warning counting the episodes not warned of in between.
 * <p>
 * Allocates mappings when it first syncs the header and the payload of an appender, and when a round reaches a rolled
 * file, which is opened then, and nothing in other rounds; the warning message is built in a string builder allocated
 * on creation.
 */
final class QueueSyncer implements Closeable, Describable {
    /** The payload bytes after which a round stops: 64 MB */
    static final long ROUND_LIMIT = 64L << 20;
    /** The number of consecutive rounds capped by the round limit that count as falling behind */
    static final int ROUNDS_BEHIND = 4;
    /** The minimum time between two warnings that syncing falls behind: 60 seconds */
    static final long WARNING_QUIET_PERIOD_NANOS = TimeUnit.SECONDS.toNanos(60);

    private final QueueFiles files;
    private final FixedMutableMapping syncFile;
    private final SyncMappings mappings;
    private final Round round;
    private final Backlog backlog;
    private long durableIndex;
    private boolean closed;

    /**
     * Creates a syncer of the given queue, whose sync file exists.
     *
     * @param files         the files of the queue
     * @param config        the configuration of the queue, with its layout
     * @param errorListener the listener warned when syncing falls behind
     */
    QueueSyncer(final QueueFiles files, final QueueConfig config, final ErrorListener errorListener) {
        this(files, config, errorListener, ROUND_LIMIT, System::nanoTime);
    }

    QueueSyncer(final QueueFiles files, final QueueConfig config, final ErrorListener errorListener,
                final long roundLimit, final LongSupplier nanoClock) {
        this.files = requireNonNull(files);
        this.round = new Round(roundLimit);
        this.backlog = new Backlog(this, errorListener, nanoClock);
        this.mappings = new SyncMappings(files, config);
        QueueSyncFile.validate(files.syncFile());
        this.syncFile = Mappings.fixedMutableMapping(files.syncFile(), OpenMode.READ_WRITE, 0, QueueSyncFile.LENGTH);
        this.durableIndex = QueueSyncFile.persistedIndex(syncFile.buffer());
    }

    /**
     * Returns the visible durable index: entries up to it are on disk.
     *
     * @return the durable index, {@link Index#NULL} if no entry is durable
     */
    long durableIndex() {
        return QueueSyncFile.visibleIndex(syncFile.buffer());
    }

    /**
     * Runs a sync round towards the last committed entry, as far as the round limit allows, and publishes the new
     * {@linkplain #durableIndex() durable index}.
     *
     * @return true if the round was capped by the round limit before the last committed entry, so that the next round
     *         should follow right away
     * @throws UncheckedIOException if this or an earlier sync of the queue failed
     * @throws IllegalStateException if this syncer is closed
     */
    boolean sync() {
        validateNotClosed(this);
        final MutableMemoryBuffer state = syncFile.buffer();
        if (QueueSyncFile.failed(state)) {
            throw new UncheckedIOException(new IOException("A sync of queue " + files.queueName() + " failed: " +
                    "its entries are synced no more until it is repaired"));
        }
        durableIndex = Math.max(durableIndex, QueueSyncFile.persistedIndex(state));
        final DynamicMutableMapping header = mappings.header();
        if (header == null) {
            return false;
        }
        final Round scanned = scan(header, durableIndex + 1);
        backlog.roundEnded(scanned.capped());
        if (scanned.isEmpty()) {
            return false;
        }
        try {
            boolean newFile = false;
            for (int i = 0; i < scanned.appenders(); i++) {
                final int appenderId = scanned.appenderId(i);
                newFile |= mappings.syncPayload(appenderId, scanned.firstPosition(appenderId),
                        scanned.lastPosition(appenderId));
            }
            newFile |= mappings.syncHeaders(scanned.firstIndex(), scanned.lastIndex());
            if (newFile) {
                FileChannels.forceDirectory(files.headerFile().getAbsoluteFile().getParentFile());
            }
            QueueSyncFile.persist(state, scanned.lastIndex());
            syncFile.sync();
        } catch (final UncheckedIOException e) {
            fail(state, e);
            throw e;
        }
        QueueSyncFile.publish(state, scanned.lastIndex());
        durableIndex = scanned.lastIndex();
        return scanned.capped();
    }

    /**
     * Scans the headers from the given index, collecting the appenders of the round and their payload ranges until the
     * round limit; returns the round
     */
    private Round scan(final DynamicMutableMapping header, final long firstIndex) {
        final Round result = round.start(firstIndex);
        long index = firstIndex;
        long hdr;
        while ((hdr = Headers.probeHeader(header, index)) != NULL_HEADER) {
            if (result.full()) {
                return result.end(true);
            }
            result.add(Headers.appenderId(hdr), Headers.payloadPosition(hdr));
            index++;
        }
        return result.end(false);
    }

    private void fail(final MutableMemoryBuffer state, final UncheckedIOException failure) {
        QueueSyncFile.markFailed(state);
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
     * The indices of a round, and its appenders with the first and last payload position of their entries in it; one
     * instance reused for every round
     */
    private static final class Round {
        private final int[] appenderIds = new int[AppenderIdPool.MAX_IDS];
        private final boolean[] inRound = new boolean[AppenderIdPool.MAX_IDS];
        private final long[] firstPositions = new long[AppenderIdPool.MAX_IDS];
        private final long[] lastPositions = new long[AppenderIdPool.MAX_IDS];
        private final long limit;
        private int appenders;
        private long bytes;
        private long firstIndex;
        private long lastIndex;
        private boolean capped;

        Round(final long limit) {
            this.limit = limit;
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
            capped = false;
            return this;
        }

        /** Ends the round, capped by the round limit or at the last committed entry */
        Round end(final boolean limitReached) {
            capped = limitReached;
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
            if (inRound[appenderId]) {
                bytes += position - lastPositions[appenderId];
            } else {
                inRound[appenderId] = true;
                appenderIds[appenders++] = appenderId;
                firstPositions[appenderId] = position;
            }
            lastPositions[appenderId] = position;
            lastIndex++;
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

        boolean capped() {
            return capped;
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
        private final DynamicMutableMapping[] payloads = new DynamicMutableMapping[AppenderIdPool.MAX_IDS];
        private final long[] lastPayloadFiles = new long[AppenderIdPool.MAX_IDS];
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
         * Syncs the payload of an appender from the first position to the end of the entry at the last; returns true if
         * it reached a file not synced before
         */
        boolean syncPayload(final int appenderId, final long first, final long last) {
            final DynamicMutableMapping payload = payload(appenderId);
            if (!payload.moveToExisting(last, EntryHeader.HEADER_LENGTH)) {
                throw new IllegalStateException("Payload of entry at position " + last + " of appender " +
                        appenderId + " does not exist in queue " + files.queueName());
            }
            final int length = Math.max(0, payload.buffer().getInt(EntryHeaderFlyweight.OFFSET_LENGTH));
            final long end = Headers.nextPayloadPosition(last, EntryHeader.HEADER_LENGTH + length);
            payload.sync(first, end - first);
            final long file = (end - 1) / maxPayloadFileSize;
            if (file > lastPayloadFiles[appenderId]) {
                lastPayloadFiles[appenderId] = file;
                return true;
            }
            return false;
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
     * Tracks capped rounds in a row: the {@link #ROUNDS_BEHIND}th starts an episode of falling behind, warned of once
     * no other was warned of within the quiet period, also later in the episode, so that frequent peaks do not flood the
     * log; the next warning counts the episodes ended without one, and a warned episode ends with a warning that
     * syncing caught up
     */
    private static final class Backlog {
        private final Describable source;
        private final ErrorListener errorListener;
        private final LongSupplier nanoClock;
        private final StringBuilder warning = new StringBuilder(256);
        private int roundsCapped;
        private long nextWarningNanos;
        private boolean episodeWarned;
        private int episodesNotWarned;

        Backlog(final Describable source, final ErrorListener errorListener, final LongSupplier nanoClock) {
            this.source = source;
            this.errorListener = requireNonNull(errorListener);
            this.nanoClock = requireNonNull(nanoClock);
            this.nextWarningNanos = nanoClock.getAsLong();
        }

        /** Counts the end of a round, capped or at the last committed entry */
        void roundEnded(final boolean capped) {
            if (capped) {
                roundCapped();
            } else {
                reachedLast();
            }
        }

        private void roundCapped() {
            if (roundsCapped < ROUNDS_BEHIND) {
                roundsCapped++;
            }
            if (roundsCapped < ROUNDS_BEHIND || episodeWarned) {
                return;
            }
            final long now = nanoClock.getAsLong();
            if (now - nextWarningNanos < 0) {
                return;
            }
            errorListener.onWarning(source, fallenBehindMessage());
            nextWarningNanos = now + WARNING_QUIET_PERIOD_NANOS;
            episodesNotWarned = 0;
            episodeWarned = true;
        }

        private void reachedLast() {
            if (episodeWarned) {
                errorListener.onWarning(source, caughtUpMessage());
                episodeWarned = false;
            } else if (roundsCapped >= ROUNDS_BEHIND) {
                episodesNotWarned++;
            }
            roundsCapped = 0;
        }

        private CharSequence fallenBehindMessage() {
            warning.setLength(0);
            warning.append("Syncing falls behind: more entries were committed since the last sync than several sync ")
                    .append("rounds sync; sync more often, with a shorter sync interval or more frequent sync requests");
            if (episodesNotWarned > 0) {
                warning.append(" (fell behind ").append(episodesNotWarned)
                        .append(episodesNotWarned == 1 ? " more time" : " more times")
                        .append(" since the last warning)");
            }
            return warning;
        }

        private CharSequence caughtUpMessage() {
            return "Syncing caught up: all committed entries are synced";
        }
    }
}
