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
 * Warns when syncing falls behind, and when it caught up again. Syncing that is busy, its rounds capped one after the
 * other, is not behind as long as it syncs entries as fast as they are appended: it falls behind once entries are
 * appended faster than they are synced for {@linkplain #BEHIND_NANOS a while}, both rates being exponential moving
 * averages over the rounds of the busy period, and the backlog grew meanwhile. At most one such warning per quiet
 * period, the next one counting the times it fell behind without a warning in between.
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
    /** The minimum time between two warnings that syncing falls behind: 60 seconds */
    static final long WARNING_QUIET_PERIOD_NANOS = TimeUnit.SECONDS.toNanos(60);

    private final QueueFiles files;
    private final QueueSyncFile syncFile;
    private final SyncMappings mappings;
    private final Round round;
    private final Backlog backlog;
    private long durableIndex;
    private boolean closed;

    /**
     * Creates a syncer of the given queue, whose sync file exists.
     *
     * @param files         the files of the queue
     * @param config        the configuration of the queue, with its layout and the lifecycle listener of the sync file
     * @param errorListener the listener warned when syncing falls behind, also the error listener of the sync file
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
        this.syncFile = QueueSyncFile.open(files.syncFile(), AccessMode.READ_WRITE, config.lifecycleListener(),
                errorListener);
        this.durableIndex = syncFile.persistedIndex();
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
        if (syncFile.failed()) {
            throw new UncheckedIOException(new IOException("A sync of queue " + files.queueName() + " failed: " +
                    "its entries are synced no more until it is repaired"));
        }
        durableIndex = Math.max(durableIndex, syncFile.persistedIndex());
        final DynamicMutableMapping header = mappings.header();
        if (header == null) {
            return false;
        }
        final Round scanned = scan(header, durableIndex + 1);
        backlog.roundScanned(scanned);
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
            syncFile.persist(scanned.lastIndex());
            syncFile.sync();
        } catch (final UncheckedIOException e) {
            fail(e);
            throw e;
        }
        syncFile.publish(scanned.lastIndex());
        durableIndex = scanned.lastIndex();
        return scanned.capped();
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
        private long lastCommittedIndex;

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
            lastCommittedIndex = lastIndex;
            return this;
        }

        /** Ends the round, capped by the round limit if the given last committed entry is after its last entry */
        Round end(final long lastCommitted) {
            lastCommittedIndex = lastCommitted;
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
     * Tracks the busy periods of syncing, in which rounds are capped one after the other, and the rates at which
     * entries are appended and synced in them, as exponential moving averages with time constant
     * {@link #RATE_TIME_CONSTANT_NANOS}, weighted by the time between rounds. Entries appended faster than synced for
     * {@link #BEHIND_NANOS}, the backlog having grown meanwhile, means falling behind; warned of once no other was
     * warned of within the quiet period, also later while still behind, so that frequent peaks do not flood the log;
     * the next warning counts the times fallen behind without one, and a busy period with a warning ends with a
     * warning that syncing caught up. The rates are counted in entries, and converted to bytes for the warning with
     * the bytes per entry of the last round that measured them.
     */
    private static final class Backlog {
        private static final long NONE = -1;
        private final Describable source;
        private final ErrorListener errorListener;
        private final LongSupplier nanoClock;
        private final StringBuilder warning = new StringBuilder(256);
        private final Sample previous = new Sample();
        private final Rates rates = new Rates();
        private long bytesPerEntry;
        private long fasterSinceNanos = NONE;
        private long backlogWhenFaster;
        private boolean behind;
        private boolean behindWarned;
        private boolean busyWarned;
        private int timesNotWarned;
        private long nextWarningNanos;

        Backlog(final Describable source, final ErrorListener errorListener, final LongSupplier nanoClock) {
            this.source = source;
            this.errorListener = requireNonNull(errorListener);
            this.nanoClock = requireNonNull(nanoClock);
            this.nextWarningNanos = nanoClock.getAsLong();
        }

        /** Counts a scanned round: capped, it updates the rates of the busy period, else it ends the busy period */
        void roundScanned(final Round scanned) {
            final long now = nanoClock.getAsLong();
            final long durable = scanned.firstIndex() - 1;
            final long committed = scanned.lastCommittedIndex();
            if (!scanned.capped()) {
                caughtUp();
                previous.set(now, durable, committed);
                return;
            }
            final long elapsedNanos = now - previous.nanos;
            if (!previous.isSet() || elapsedNanos <= 0) {
                previous.set(now, durable, committed);
                return;
            }
            rates.update(committed - previous.committed, durable - previous.durable, elapsedNanos);
            previous.set(now, durable, committed);
            final long bytes = scanned.bytesPerEntry();
            if (bytes > 0) {
                bytesPerEntry = bytes;
            }
            if (rates.appendingFaster()) {
                appendingFaster(now, committed - durable);
            } else {
                endBehind();
            }
        }

        private void appendingFaster(final long now, final long backlog) {
            if (fasterSinceNanos == NONE) {
                fasterSinceNanos = now;
                backlogWhenFaster = backlog;
                return;
            }
            if (behindWarned || now - fasterSinceNanos < BEHIND_NANOS || backlog <= backlogWhenFaster) {
                return;
            }
            behind = true;
            if (now - nextWarningNanos < 0) {
                return;
            }
            errorListener.onWarning(source, fallenBehindMessage(now - fasterSinceNanos, backlog));
            nextWarningNanos = now + WARNING_QUIET_PERIOD_NANOS;
            timesNotWarned = 0;
            behindWarned = true;
            busyWarned = true;
        }

        private void endBehind() {
            if (behind && !behindWarned) {
                timesNotWarned++;
            }
            fasterSinceNanos = NONE;
            behind = false;
            behindWarned = false;
        }

        private void caughtUp() {
            endBehind();
            rates.reset();
            if (busyWarned) {
                errorListener.onWarning(source, caughtUpMessage());
                busyWarned = false;
            }
        }

        private CharSequence fallenBehindMessage(final long behindNanos, final long backlog) {
            warning.setLength(0);
            warning.append("Syncing falls behind: for ").append(TimeUnit.NANOSECONDS.toSeconds(behindNanos))
                    .append(" s, entries were appended at about ");
            appendAmount(rates.appendRate());
            warning.append("/s and synced at about ");
            appendAmount(rates.syncRate());
            warning.append("/s, about ");
            appendAmount(backlog);
            warning.append(" are not synced; the disk syncs slower than entries are appended");
            if (timesNotWarned > 0) {
                warning.append(" (fell behind ").append(timesNotWarned)
                        .append(timesNotWarned == 1 ? " more time" : " more times")
                        .append(" since the last warning)");
            }
            return warning;
        }

        /** Appends the given number of entries in bytes, or as entries if the bytes per entry are unknown */
        private void appendAmount(final long entries) {
            if (bytesPerEntry == 0) {
                warning.append(entries).append(entries == 1 ? " entry" : " entries");
                return;
            }
            final long bytes = entries * bytesPerEntry;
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

    /** The durable and last committed index when a round was scanned */
    private static final class Sample {
        private long nanos;
        private long durable = Index.NULL;
        private long committed = Index.NULL - 1;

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
