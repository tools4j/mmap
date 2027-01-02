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

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.tools4j.mmap.core.base.NanoClock;
import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;
import org.tools4j.mmap.mapping.impl.RegionMetricsImpl;
import org.tools4j.mmap.mapping.unsafe.AdaptiveAheadToucher.DistanceSettings;
import org.tools4j.mmap.mapping.unsafe.AdaptiveAheadToucher.ProgressRate;
import org.tools4j.mmap.mapping.unsafe.AdaptiveAheadToucher.TouchDistance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.longThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.tools4j.mmap.core.unsafe.Pages.PAGE_SIZE;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_ADDRESS;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_POSITION;

/**
 * Unit test for {@link AdaptiveAheadToucher}.
 */
class AdaptiveAheadToucherTest {

    private static final int P = PAGE_SIZE;
    private static final int REGION_SIZE = 64 * P;
    private static final long A = 1L << 40;
    private static final long MICROS = 1_000;
    private static final long MILLIS = 1_000_000;

    private static final int MIN_DISTANCE = 4 * P;

    private static DistanceSettings settings(final int maxDistance) {
        return settings(MIN_DISTANCE, maxDistance);
    }

    private static DistanceSettings settings(final int minDistance, final int maxDistance) {
        return new DistanceSettings(minDistance, maxDistance, MILLIS);
    }

    /** A clock the test advances */
    private static final class TestClock implements NanoClock {
        long nanos = 1_000_000_000L;

        @Override
        public long nanoTime() {
            return nanos;
        }
    }

    @Nested
    class Toucher {
        private final MutableMemoryBuffer memory = MemoryBuffers.allocateDirect(REGION_SIZE, P);
        private final FileMapper fileMapper = mock(FileMapper.class);
        private final RegionMapper regionMapper = mock(RegionMapper.class);
        private final PageToucher pageToucher = mock(PageToucher.class);
        private final TestClock clock = new TestClock();

        private AdaptiveAheadToucher toucher(final DistanceSettings settings) {
            return new AdaptiveAheadToucher(settings, 0, 0, clock,
                    new RegionMetricsImpl(REGION_SIZE, false, REGION_SIZE, false), pageToucher);
        }

        /** Places the requester in region 5 at the given offset */
        private void enterRegion(final AdaptiveAheadToucher toucher, final long offset) {
            toucher.state().regionChanged(5L * REGION_SIZE + offset, 5L * REGION_SIZE, memory.address(), false,
                    NULL_POSITION, NULL_ADDRESS, regionMapper);
        }

        @Test
        void touchesTheHeadOfRegionsMappedAheadForward() {
            final AdaptiveAheadToucher toucher = toucher(settings(0));
            toucher.mappedCallback().onMapped(REGION_SIZE, A);
            enterRegion(toucher, 8);
            toucher.mappedCallback().onMapped(6L * REGION_SIZE, A);
            verify(pageToucher, times(2)).touch(A, MIN_DISTANCE);
        }

        @Test
        void touchesTheTailOfRegionsMappedAheadBackward() {
            final AdaptiveAheadToucher toucher = toucher(settings(0));
            enterRegion(toucher, 8);
            toucher.mappedCallback().onMapped(4L * REGION_SIZE, A);
            verify(pageToucher).touch(A + REGION_SIZE - MIN_DISTANCE, MIN_DISTANCE);
        }

        @Test
        void touchesHeadAndTailWithinTheRegionOfAWindow() {
            final AdaptiveAheadToucher toucher = new AdaptiveAheadToucher(settings(2 * REGION_SIZE, 0), 0, P, clock,
                    new RegionMetricsImpl(REGION_SIZE, true, 16L * REGION_SIZE, false), pageToucher);
            enterRegion(toucher, 8);
            toucher.mappedCallback().onMapped(6L * REGION_SIZE, A);
            toucher.mappedCallback().onMapped(4L * REGION_SIZE, A);
            verify(pageToucher, times(2)).touch(A, REGION_SIZE);
        }

        @Test
        void touchesNothingAheadWithoutMinDistanceUntilAdapted() {
            final AdaptiveAheadToucher toucher = toucher(settings(0, 0));
            enterRegion(toucher, 8);
            assertEquals(0, toucher.touch(fileMapper));
            toucher.mappedCallback().onMapped(6L * REGION_SIZE, memory.address());
            verify(pageToucher, never()).touch(anyLong(), anyLong());
        }

        @Test
        void adaptsTheDistanceMovingBackward() {
            final AdaptiveAheadToucher toucher = toucher(settings(16 * P));
            enterRegion(toucher, 56L * P);
            for (long offset = 56L * P; offset >= 32L * P; offset -= 8L * P) {
                clock.nanos += MICROS;
                toucher.state().moved(5L * REGION_SIZE + offset);
                toucher.touch(fileMapper);
            }
            toucher.mappedCallback().onMapped(4L * REGION_SIZE, A);
            verify(pageToucher).touch(longThat(address -> address > A && address < A + REGION_SIZE),
                    longThat(bytes -> bytes > MIN_DISTANCE));
            verify(pageToucher, never()).touch(eq(A), anyLong());
        }

        @Test
        void describesItsSettings() {
            final String description = toucher(settings(0)).toString();
            assertTrue(description.startsWith("(leadNanos=1000000|min=") && description.endsWith("|chunk=0)"),
                    description);
        }
    }

    @Nested
    class Distance {
        private final TestClock clock = new TestClock();

        /** Advances 8 pages per step from position 0, completing a rate sample each */
        private void advance(final TouchDistance distance, final int steps, final long stepNanos) {
            long position = 0;
            for (int i = 0; i < steps; i++) {
                clock.nanos += stepNanos;
                position += 8L * P;
                distance.adapt(position);
            }
        }

        @Test
        void startsAtTheMinDistanceInPages() {
            assertEquals(MIN_DISTANCE, new TouchDistance(settings(0), clock, REGION_SIZE).bytes());
            assertEquals(2 * P, new TouchDistance(settings(P + 1, 0), clock, REGION_SIZE).bytes());
            assertEquals(0, new TouchDistance(settings(0, 0), clock, REGION_SIZE).bytes());
            assertEquals(REGION_SIZE, new TouchDistance(settings(2 * REGION_SIZE, 0), clock, REGION_SIZE).bytes());
        }

        @Test
        void followsTheRateTimesTheLeadTime() {
            final int mappingSize = 4096 * P;
            final TouchDistance distance = new TouchDistance(settings(0), clock, mappingSize);
            distance.adapt(0);
            //8 pages per 10 us for 20 ms: 800 pages per ms
            advance(distance, 2000, 10 * MICROS);
            assertTrue(distance.bytes() >= 800 * P && distance.bytes() <= 801 * P, "bytes=" + distance.bytes());
            assertEquals(0, distance.bytes() % P);
        }

        @Test
        void staysBetweenTheMinAndMaxDistance() {
            final TouchDistance fast = new TouchDistance(settings(32 * P), clock, REGION_SIZE);
            fast.adapt(0);
            advance(fast, 100, 1);
            assertEquals(32 * P, fast.bytes());
            final TouchDistance slow = new TouchDistance(settings(0), clock, REGION_SIZE);
            slow.adapt(0);
            advance(slow, 100, 9 * MILLIS);
            assertEquals(MIN_DISTANCE, slow.bytes());
            final TouchDistance noMin = new TouchDistance(settings(0, 0), clock, REGION_SIZE);
            noMin.adapt(0);
            advance(noMin, 100, 9 * MILLIS);
            assertEquals(P, noMin.bytes(), "a slow rate still rounds up to a page");
            final TouchDistance maxBelowMin = new TouchDistance(settings(8 * P, 2 * P), clock, REGION_SIZE);
            maxBelowMin.adapt(0);
            advance(maxBelowMin, 100, 1);
            assertEquals(8 * P, maxBelowMin.bytes());
        }
    }

    @Nested
    class Rate {
        private static final long SAMPLE_BYTES = 8L * P;
        private final TestClock clock = new TestClock();
        private final ProgressRate rate = new ProgressRate(clock, SAMPLE_BYTES);

        private boolean sampleAfter(final long nanos, final long position) {
            clock.nanos += nanos;
            return rate.sample(position);
        }

        /** Samples at a constant rate in steps of the sample bytes, forward or backward, returning the position */
        private long constant(final long from, final int samples, final long nanosPerSample, final long step) {
            long position = from;
            for (int i = 0; i < samples; i++) {
                position += step;
                assertTrue(sampleAfter(nanosPerSample, position));
            }
            return position;
        }

        @Test
        void samplesOnceTheProgressSpansTheSampleBytes() {
            assertFalse(sampleAfter(0, 0), "first position");
            assertFalse(sampleAfter(MICROS, P));
            assertFalse(sampleAfter(MICROS, P), "same position");
            assertFalse(sampleAfter(MICROS, SAMPLE_BYTES - 1));
            assertTrue(sampleAfter(MICROS, SAMPLE_BYTES));
            assertTrue(rate.upperRate() > 0);
        }

        @Test
        void restartsTheSampleAfterAChangeOfDirectionOrAPause() {
            assertFalse(sampleAfter(0, 4 * SAMPLE_BYTES));
            assertFalse(sampleAfter(MICROS, 2 * SAMPLE_BYTES), "turned backward");
            assertFalse(sampleAfter(MICROS, SAMPLE_BYTES + P));
            assertTrue(sampleAfter(MICROS, SAMPLE_BYTES));
            final double upperRate = rate.upperRate();
            assertFalse(sampleAfter(MICROS, 2 * SAMPLE_BYTES), "turned forward");
            assertFalse(sampleAfter(ProgressRate.IDLE_NANOS + 1, 3 * SAMPLE_BYTES), "pause");
            assertEquals(upperRate, rate.upperRate());
            assertTrue(sampleAfter(MICROS, 4 * SAMPLE_BYTES));
        }

        @Test
        void convergesToAConstantRate() {
            assertFalse(sampleAfter(0, 0));
            constant(0, 2000, 10 * MICROS, SAMPLE_BYTES);
            final double expected = (double) SAMPLE_BYTES / (10 * MICROS);
            assertEquals(expected, rate.upperRate(), expected * 1e-4);
        }

        @Test
        void convergesToAConstantRateMovingBackward() {
            final long from = 3000 * SAMPLE_BYTES;
            assertFalse(sampleAfter(0, from));
            assertFalse(sampleAfter(10 * MICROS, from - SAMPLE_BYTES), "turned backward");
            constant(from - SAMPLE_BYTES, 2000, 10 * MICROS, -SAMPLE_BYTES);
            final double expected = (double) SAMPLE_BYTES / (10 * MICROS);
            assertEquals(expected, rate.upperRate(), expected * 1e-4);
        }

        @Test
        void estimatesHighWhileTheRateChanges() {
            assertFalse(sampleAfter(0, 0));
            final long position = constant(0, 2000, 10 * MICROS, SAMPLE_BYTES);
            //twice as fast for one half-life
            constant(position, (int) (ProgressRate.HALF_LIFE_NANOS / (5 * MICROS)), 5 * MICROS, SAMPLE_BYTES);
            assertTrue(rate.upperRate() > (double) SAMPLE_BYTES / (5 * MICROS), "upperRate=" + rate.upperRate());
        }
    }
}
