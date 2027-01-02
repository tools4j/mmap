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
package org.tools4j.mmap.mapping.unsafe;

import org.tools4j.mmap.core.base.Describable;
import org.tools4j.mmap.core.base.NanoClock;
import org.tools4j.mmap.mapping.api.RegionMetrics;
import org.tools4j.mmap.mapping.config.MappingConfigurations;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.core.unsafe.Pages.PAGE_SIZE;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_POSITION;
import static org.tools4j.mmap.mapping.unsafe.WindowToucher.pages;

/**
 * Touches adaptively: of each region mapped ahead the end the requester enters it from, its head forward and its tail
 * backward, then the pages ahead of the requester's position through a {@link WindowToucher}, forward also an overlap
 * past the region end, both up to the {@linkplain TouchDistance distance} following the requester's rate. Plain state,
 * runtime thread only.
 */
final class AdaptiveAheadToucher implements AheadToucher {
    private final TouchDistance distance;
    private final WindowToucher windowToucher;
    private final int regionSize;
    private final PageToucher pageToucher;
    private final AheadMapper.MappedCallback mappedCallback = this::onMapped;

    /**
     * Constructor.
     *
     * @param settings      the distance settings
     * @param chunk         the most bytes touched per round ahead of the position, 0 for no limit
     * @param overlap       the bytes touched past the region end, 0 for none
     * @param clock         the clock the requester's rate is measured with
     * @param regionMetrics the region metrics of the mapping
     * @param pageToucher   touches the pages
     */
    AdaptiveAheadToucher(final DistanceSettings settings, final int chunk, final int overlap, final NanoClock clock,
                         final RegionMetrics regionMetrics, final PageToucher pageToucher) {
        this.distance = new TouchDistance(settings, clock, regionMetrics.regionSize());
        this.windowToucher = new WindowToucher(distance::adapt, false, chunk, overlap, regionMetrics, pageToucher);
        this.regionSize = regionMetrics.regionSize();
        this.pageToucher = requireNonNull(pageToucher);
    }

    @Override
    public TouchAheadState state() {
        return windowToucher.state();
    }

    @Override
    public AheadMapper.MappedCallback mappedCallback() {
        return mappedCallback;
    }

    private void onMapped(final long position, final long address) {
        final int bytes = Math.min(distance.bytes(), regionSize);
        if (bytes == 0) {
            return;
        }
        if (position < windowToucher.state().position()) {
            //moving backwards
            pageToucher.touch(address + regionSize - bytes, bytes);
        } else {
            pageToucher.touch(address, bytes);
        }
    }

    @Override
    public int touch(final FileMapper fileMapper) {
        return windowToucher.touch(fileMapper);
    }

    @Override
    public StringBuilder describeTo(final StringBuilder sb) {
        return windowToucher.describeTo(distance.describeTo(sb.append('(')).append('|')).append(')');
    }

    @Override
    public String toString() {
        return Describable.describe(this);
    }

    /**
     * The settings of the touch-ahead distance.
     *
     * @param minDistance the min distance in bytes, 0 allowed
     * @param maxDistance the max distance in bytes, 0 for the region size
     * @param leadNanos   the lead time the rate is multiplied with
     */
    record DistanceSettings(int minDistance, int maxDistance, long leadNanos) {
        /** The settings of the system properties */
        DistanceSettings() {
            this(MappingConfigurations.defaultTouchAheadMin(),
                    MappingConfigurations.defaultTouchAheadMax(),
                    MappingConfigurations.defaultTouchAheadLeadNanos());
        }
    }

    /**
     * The touch-ahead distance beyond the requester's page: its {@linkplain ProgressRate rate} times the lead time, in
     * whole pages between the min and max distance, the min distance until adapted. Plain state, one thread only.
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

        TouchDistance(final DistanceSettings settings, final NanoClock clock, final int regionSize) {
            this.rate = new ProgressRate(clock, 8L * PAGE_SIZE);
            this.min = pages(settings.minDistance(), regionSize);
            this.max = Math.max(min, pages(settings.maxDistance() == 0 ? regionSize : settings.maxDistance(),
                    regionSize));
            this.leadNanos = settings.leadNanos();
            this.bytes = min;
            this.maxUsed = min;
        }

        /** The distance in bytes, whole pages */
        int bytes() {
            return bytes;
        }

        /** Adapts the distance to the rate once the requester's position completes a rate sample, returning it */
        int adapt(final long position) {
            if (!rate.sample(position)) {
                return bytes;
            }
            //NOTE: the cast saturates, the max distance caps it
            final long distance = Math.min((long) (rate.upperRate() * leadNanos), max);
            bytes = Math.max(min, (int) ((distance + PAGE_SIZE - 1) & -PAGE_SIZE));
            maxUsed = Math.max(maxUsed, bytes);
            sum += bytes;
            adaptations++;
            return bytes;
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
     * The progress rate of the requester in bytes per nanosecond in the direction it moves, estimated high: its average
     * plus four times its mean deviation (Jacobson's estimator of TCP's retransmission timeout), moving with a
     * half-life and half of it, so that both adapt in time rather than per sample. Each sample spans at least a
     * minimum progress, as the position is published once per page; the window restarts after a pause or a change of
     * direction. Plain state, one thread only.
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
        private boolean backward;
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
            final boolean back = position < previous;
            final boolean turned = back != backward;
            previousPosition = position;
            previousNanos = now;
            backward = back;
            if (previous < 0 || turned || sinceMove > IDLE_NANOS) {
                windowPosition = position;
                windowNanos = now;
                return false;
            }
            final long advance = Math.abs(position - windowPosition);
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
