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
package org.tools4j.mmap.mapping.unsafe;

import org.tools4j.mmap.core.base.Describable;
import org.tools4j.mmap.core.base.ErrorListener;
import org.tools4j.mmap.core.base.NanoClock;
import org.tools4j.mmap.core.internal.FileStores;
import org.tools4j.mmap.mapping.api.RegionMetrics;
import org.tools4j.mmap.mapping.config.MappingConfigurations;
import org.tools4j.mmap.mapping.config.TouchAheadMode;

import java.io.File;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.core.internal.Pages.PAGE_SIZE;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_ADDRESS;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_POSITION;

/**
 * Touches the pages of a requester's mapping ahead of its use on the runtime thread, through a {@link PageToucher}:
 * each region {@linkplain #mappedCallback() mapped ahead}, its head adaptively, else whole once, tracked by a forward
 * high-water mark; then, in the requester's own mapping of its current region, not beyond the mapping, adaptively from
 * the page after the position's again after a new region or a move back, and from the position's page after a sync of
 * the file, which write-protects pages, up to the {@linkplain TouchDistance distance} beyond the position's page,
 * following the requester's rate; for whole regions only after a sync of a writable file on disk, from the position's
 * page to the end of the mapping. At most a chunk per round if limited, so that no single call keeps the requester's
 * pages busy for long.
 * <p>
 * The region is {@linkplain TouchAheadState#hold(long) held} while touched, so that the requester leaving it
 * meanwhile unmaps it only once released. State and statistics are plain, runtime thread only, read for describing
 * after the runner stopped.
 */
final class AheadToucher implements Describable {
    /** The requester's region and position, null if only whole regions are touched as they are mapped ahead */
    final TouchAheadState state;
    private final TouchAheadSettings settings;
    private final TouchDistance distance;
    private final TouchWindow window;
    private final int regionMask;
    private final int mappingSize;
    private final PageToucher pageToucher;
    private final AheadMapper.MappedCallback mappedCallback = this::onMapped;
    /** The end of the regions touched whole, a forward high-water mark, so that each is touched once */
    private long touchedEnd;

    /**
     * Constructor.
     *
     * @param settings           the settings
     * @param clock              the clock the requester's rate is measured with
     * @param regionMetrics      the region metrics of the mapping
     * @param retouchesAfterSync for whole regions: whether the rest of the requester's region is touched again after
     *                           a sync of the file, as for writable files on disk; ignored when touching adaptively
     * @param pageToucher        touches the pages
     */
    AheadToucher(final TouchAheadSettings settings, final NanoClock clock, final RegionMetrics regionMetrics,
                 final boolean retouchesAfterSync, final PageToucher pageToucher) {
        this.state = settings.adaptive() || retouchesAfterSync ? new TouchAheadState() : null;
        this.settings = requireNonNull(settings);
        this.distance = new TouchDistance(settings, clock, regionMetrics.mappingSize());
        this.window = new TouchWindow(settings, regionMetrics.mappingSize());
        this.regionMask = regionMetrics.regionSize() - 1;
        this.mappingSize = regionMetrics.mappingSize();
        this.pageToucher = requireNonNull(pageToucher);
    }

    /**
     * Returns a toucher for the resolved mode with the settings of the system properties, retouching whole regions
     * after a sync for a writable mapping on disk, or null if touching ahead is off
     *
     * @param writable      whether the mapping is writable
     * @param file          the mapped file
     * @param source        the source of warnings
     * @param errorListener the listener warned when pages are touched instead of populated
     */
    static AheadToucher create(final TouchAheadMode touchAheadMode, final RegionMetrics regionMetrics,
                               final boolean writable, final File file, final Describable source,
                               final ErrorListener errorListener) {
        if (touchAheadMode == TouchAheadMode.OFF) {
            return null;
        }
        final boolean adaptive = touchAheadMode == TouchAheadMode.ADAPTIVE;
        final boolean retouchesAfterSync = !adaptive && writable && !FileStores.isInMemory(FileStores.type(file));
        return new AheadToucher(new TouchAheadSettings(adaptive), NanoClock.SYSTEM, regionMetrics, retouchesAfterSync,
                new PageToucher(MappingConfigurations.defaultPreTouchMethod(), writable, source, file, errorListener));
    }

    /** The distance rounded up to whole pages, at most the mapping size */
    static int pages(final long distance, final int mappingSize) {
        return (int) Math.min((distance + PAGE_SIZE - 1) & -PAGE_SIZE, mappingSize);
    }

    /** Touches each region mapped ahead before the requester uses it: its head adaptively, else whole once */
    AheadMapper.MappedCallback mappedCallback() {
        return mappedCallback;
    }

    private void onMapped(final long position, final long address) {
        if (settings.adaptive()) {
            if (distance.bytes() > 0) {
                pageToucher.touch(address, distance.bytes());
            }
            return;
        }
        final long end = position + mappingSize;
        if (end > touchedEnd) {
            touchedEnd = end;
            pageToucher.touch(address, mappingSize);
        }
    }

    /**
     * Touches ahead of the requester's position, or after a sync of the file counted by the file mapper, unless
     * touching whole regions only as they are mapped ahead.
     *
     * @return 1 if pages were touched, else 0
     */
    int touch(final FileMapper fileMapper) {
        if (state == null) {
            return 0;
        }
        final long address = state.regionAddress();
        if (address == NULL_ADDRESS) {
            return 0;
        }
        final long position = state.position();
        if (position < 0) {
            return 0;
        }
        if (settings.adaptive()) {
            distance.adapt(position);
        }
        //NOTE: a position of a later region (racing) still gives a window within this region's mapping
        final long page = (position & regionMask) & -PAGE_SIZE;
        if (!window.next(address, page, fileMapper.syncCount(), distance.bytes()) || !state.hold(address)) {
            return 0;
        }
        try {
            pageToucher.touch(window.start(), window.end() - window.start());
        } finally {
            state.release();
        }
        window.touched();
        return 1;
    }

    @Override
    public StringBuilder describeTo(final StringBuilder sb) {
        if (!settings.adaptive()) {
            return state == null ? sb.append("(once)") :
                    window.describeTo(sb.append("(retouchAfterSync|")).append(')');
        }
        return window.describeTo(distance.describeTo(sb.append('(')).append('|')).append(')');
    }

    @Override
    public String toString() {
        return Describable.describe(this);
    }

    record TouchAheadSettings(boolean adaptive,
                              int minDistance,
                              int maxDistance,
                              long leadNanos,
                              int chunk) {
        TouchAheadSettings(final boolean adaptive) {
            this(adaptive,
                    MappingConfigurations.defaultTouchAheadMin(),
                    MappingConfigurations.defaultTouchAheadMax(),
                    MappingConfigurations.defaultTouchAheadLeadNanos(),
                    MappingConfigurations.defaultTouchAheadChunk());
        }
    }

    /**
     * The pages to touch next in a region's mapping, from the position's page or the page after it up to the distance
     * beyond the position's page, without those touched already, at most a chunk. Plain state, one thread only.
     */
    static final class TouchWindow implements Describable {
        private final boolean adaptive;
        private final int mappingSize;
        /** The most bytes touched per round, 0 for no limit */
        private final int chunk;
        private long regionAddress = NULL_ADDRESS;
        private long syncCount;
        private long touchedFrom;
        private long touchedEnd;
        private long start;
        private long end;

        TouchWindow(final TouchAheadSettings settings, final int mappingSize) {
            this.adaptive = settings.adaptive();
            this.mappingSize = mappingSize;
            this.chunk = settings.chunk() == 0 ? 0 : pages(settings.chunk(), mappingSize);
        }

        /**
         * Moves the window to the position's page in the region's mapping, returning whether there are pages to touch,
         * from {@link #start()} to {@link #end()}; a new region, a move back or a sync starts touching anew
         *
         * @param address  the address of the region's mapping
         * @param page     the offset of the position's page in the region
         * @param sync     the file's sync count
         * @param distance the distance to touch ahead beyond the position's page in bytes
         */
        boolean next(final long address, final long page, final long sync, final int distance) {
            final boolean synced = sync != syncCount;
            //NOTE: the requester faulted its own page in already, unless a sync write-protected it since
            final long from = address + (synced ? page : page + PAGE_SIZE);
            final long to = address + Math.min(page + PAGE_SIZE + distance, mappingSize);
            if (address != regionAddress || from < touchedFrom || synced) {
                regionAddress = address;
                //NOTE: whole regions were touched as they were mapped ahead
                touchedEnd = adaptive || synced ? from : to;
                syncCount = sync;
            }
            touchedFrom = from;
            start = Math.max(from, touchedEnd);
            if (start >= to) {
                return false;
            }
            end = chunk == 0 ? to : Math.min(to, start + chunk);
            return true;
        }

        /** The address of the first page to touch */
        long start() {
            return start;
        }

        /** The address after the last page to touch */
        long end() {
            return end;
        }

        /** Marks the pages from {@link #start()} to {@link #end()} touched */
        void touched() {
            touchedEnd = end;
        }

        @Override
        public StringBuilder describeTo(final StringBuilder sb) {
            return sb.append("chunk=").append(chunk);
        }

        @Override
        public String toString() {
            return Describable.describe(this);
        }
    }

    /**
     * The touch-ahead distance beyond the requester's page: its {@linkplain ProgressRate rate} times the lead time, in
     * whole pages between the min and max distance, fixed at the min distance unless adapted, the mapping size for
     * whole regions. Plain state, one thread only.
     */
    static final class TouchDistance implements Describable {
        private final ProgressRate rate;
        private final int min;
        private final int max;
        private final long leadNanos;
        private int bytes;
        private int maxUsed;
        private long sum;
        private long adaptations;

        TouchDistance(final TouchAheadSettings settings, final NanoClock clock, final int mappingSize) {
            this.rate = new ProgressRate(clock, 8L * PAGE_SIZE);
            this.min = settings.adaptive() ? pages(settings.minDistance(), mappingSize) : mappingSize;
            this.max = Math.max(min, pages(settings.maxDistance() == 0 ? mappingSize : settings.maxDistance(),
                    mappingSize));
            this.leadNanos = settings.leadNanos();
            this.bytes = min;
            this.maxUsed = min;
        }

        /** The distance in bytes, whole pages */
        int bytes() {
            return bytes;
        }

        /** Adapts the distance to the rate once the requester's position completes a rate sample */
        void adapt(final long position) {
            if (!rate.sample(position)) {
                return;
            }
            //NOTE: the cast saturates, the max distance caps it
            final long distance = Math.min((long) (rate.upperRate() * leadNanos), max);
            bytes = Math.max(min, (int) ((distance + PAGE_SIZE - 1) & -PAGE_SIZE));
            maxUsed = Math.max(maxUsed, bytes);
            sum += bytes;
            adaptations++;
        }

        @Override
        public StringBuilder describeTo(final StringBuilder sb) {
            return sb.append("leadNanos=").append(leadNanos)
                    .append("|min=").append(min)
                    .append("|max=").append(max)
                    .append("|maxUsed=").append(maxUsed)
                    .append("|avgUsed=").append(adaptations == 0 ? bytes : sum / adaptations);
        }

        @Override
        public String toString() {
            return Describable.describe(this);
        }
    }

    /**
     * The progress rate of the requester in bytes per nanosecond, estimated high: its average plus four times its mean
     * deviation (Jacobson's estimator of TCP's retransmission timeout), moving with a half-life and half of it, so
     * that both adapt in time rather than per sample. Each sample spans at least a minimum progress, as the position
     * is published once per page; the window restarts after a pause or a move back. Plain state, one thread only.
     */
    static final class ProgressRate {
        static final long HALF_LIFE_NANOS = 1_000_000;
        /** A requester not advancing for longer is pausing, its next progress is no rate sample */
        static final long IDLE_NANOS = 10_000_000;
        private static final double LN_2 = Math.log(2);
        private final NanoClock clock;
        private final long sampleBytes;
        private long previousPosition = NULL_POSITION;
        private long previousNanos;
        private long windowPosition;
        private long windowNanos;
        private double rate;
        private double deviation;

        ProgressRate(final NanoClock clock, final long sampleBytes) {
            this.clock = requireNonNull(clock);
            this.sampleBytes = sampleBytes;
        }

        /** Returns true if the position completed a sample, changing the {@linkplain #upperRate() upper rate} */
        boolean sample(final long position) {
            if (position == previousPosition) {
                return false;
            }
            final long now = clock.nanoTime();
            final long previous = previousPosition;
            final long sinceMove = now - previousNanos;
            previousPosition = position;
            previousNanos = now;
            if (previous < 0 || position < previous || sinceMove > IDLE_NANOS) {
                windowPosition = position;
                windowNanos = now;
                return false;
            }
            final long advance = position - windowPosition;
            final long elapsed = now - windowNanos;
            if (advance < sampleBytes || elapsed <= 0) {
                return false;
            }
            windowPosition = position;
            windowNanos = now;
            final double error = (double) advance / elapsed - rate;
            rate += error * (1 - Math.exp(-LN_2 * elapsed / HALF_LIFE_NANOS));
            deviation += (Math.abs(error) - deviation) * (1 - Math.exp(-2 * LN_2 * elapsed / HALF_LIFE_NANOS));
            return true;
        }

        /** The average rate plus four mean deviations, in bytes per nanosecond */
        double upperRate() {
            return rate + 4 * deviation;
        }
    }
}
