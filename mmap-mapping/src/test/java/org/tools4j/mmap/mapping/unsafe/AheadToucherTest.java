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

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.tools4j.mmap.core.base.Describable;
import org.tools4j.mmap.core.base.NanoClock;
import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;
import org.tools4j.mmap.core.config.CoreConfigurations;
import org.tools4j.mmap.mapping.config.PreTouchMethod;
import org.tools4j.mmap.mapping.config.TouchAheadMode;
import org.tools4j.mmap.mapping.impl.RegionMetricsImpl;
import org.tools4j.mmap.mapping.unsafe.AheadToucher.ProgressRate;
import org.tools4j.mmap.mapping.unsafe.AheadToucher.TouchAheadSettings;
import org.tools4j.mmap.mapping.unsafe.AheadToucher.TouchDistance;
import org.tools4j.mmap.mapping.unsafe.AheadToucher.TouchWindow;

import java.io.File;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.tools4j.mmap.core.internal.Pages.PAGE_SIZE;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_ADDRESS;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_POSITION;

/**
 * Unit test for {@link AheadToucher}.
 */
class AheadToucherTest {

    private static final int P = PAGE_SIZE;
    private static final int REGION_SIZE = 64 * P;
    private static final long A = 1L << 40;
    private static final long B = 2L << 40;
    private static final long MICROS = 1_000;
    private static final long MILLIS = 1_000_000;

    private static final int MIN_DISTANCE = 4 * P;

    private static TouchAheadSettings settings(final boolean adaptive, final int maxDistance, final int chunk) {
        return settings(adaptive, MIN_DISTANCE, maxDistance, chunk);
    }

    private static TouchAheadSettings settings(final boolean adaptive, final int minDistance, final int maxDistance,
                                               final int chunk) {
        return new TouchAheadSettings(PreTouchMethod.AUTO, adaptive, minDistance, maxDistance, MILLIS, chunk);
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
    class Window {
        private static final long PAGE = P;

        private TouchWindow window(final boolean adaptive, final int chunk) {
            return new TouchWindow(settings(adaptive, 0, chunk), REGION_SIZE);
        }

        private void assertWindow(final TouchWindow window, final long start, final long end) {
            assertEquals(start, window.start(), "start");
            assertEquals(end, window.end(), "end");
        }

        @Test
        void touchesFromThePageAfterThePositionsUpToTheDistanceOnce() {
            final TouchWindow window = window(true, 0);
            assertTrue(window.next(A, 2 * PAGE, 0, 4 * P));
            assertWindow(window, A + 3 * PAGE, A + 7 * PAGE);
            window.touched();
            assertFalse(window.next(A, 2 * PAGE, 0, 4 * P));
            assertTrue(window.next(A, 3 * PAGE, 0, 4 * P));
            assertWindow(window, A + 7 * PAGE, A + 8 * PAGE);
        }

        @Test
        void touchesNothingAheadWithoutDistance() {
            final TouchWindow window = window(true, 0);
            assertFalse(window.next(A, 2 * PAGE, 0, 0));
            assertTrue(window.next(A, 2 * PAGE, 0, P));
            assertWindow(window, A + 3 * PAGE, A + 4 * PAGE);
        }

        @Test
        void offersPagesAgainUntilTouched() {
            final TouchWindow window = window(true, 0);
            assertTrue(window.next(A, 0, 0, 4 * P));
            assertTrue(window.next(A, 0, 0, 4 * P));
            assertWindow(window, A + PAGE, A + 5 * PAGE);
        }

        @Test
        void touchesAtMostAChunkAtATime() {
            final TouchWindow window = window(true, 2 * P);
            assertTrue(window.next(A, 0, 0, 8 * P));
            assertWindow(window, A + PAGE, A + 3 * PAGE);
            window.touched();
            assertTrue(window.next(A, 0, 0, 8 * P));
            assertWindow(window, A + 3 * PAGE, A + 5 * PAGE);
        }

        @Test
        void startsAnewAfterAMoveBack() {
            final TouchWindow window = window(true, 0);
            assertTrue(window.next(A, 8 * PAGE, 0, 4 * P));
            window.touched();
            assertTrue(window.next(A, 2 * PAGE, 0, 4 * P));
            assertWindow(window, A + 3 * PAGE, A + 7 * PAGE);
        }

        @Test
        void startsAnewInANewRegion() {
            final TouchWindow window = window(true, 0);
            assertTrue(window.next(A, 2 * PAGE, 0, 4 * P));
            window.touched();
            assertTrue(window.next(B, 2 * PAGE, 0, 4 * P));
            assertWindow(window, B + 3 * PAGE, B + 7 * PAGE);
        }

        @Test
        void startsAnewFromThePositionsPageAfterASync() {
            final TouchWindow window = window(true, 0);
            assertTrue(window.next(A, 2 * PAGE, 0, 4 * P));
            window.touched();
            assertTrue(window.next(A, 2 * PAGE, 1, 4 * P));
            assertWindow(window, A + 2 * PAGE, A + 7 * PAGE);
            window.touched();
            assertFalse(window.next(A, 2 * PAGE, 1, 4 * P));
        }

        @Test
        void endsAtTheEndOfTheMapping() {
            final TouchWindow window = window(true, 0);
            assertTrue(window.next(A, REGION_SIZE - 2 * PAGE, 0, 8 * P));
            assertWindow(window, A + REGION_SIZE - P, A + REGION_SIZE);
            window.touched();
            assertFalse(window.next(A, REGION_SIZE - P, 0, 8 * P));
        }

        @Test
        void wholeRegionsTouchOnlyAfterASyncToTheEndOfTheMapping() {
            final TouchWindow window = window(false, 0);
            assertFalse(window.next(A, 2 * PAGE, 0, REGION_SIZE));
            assertFalse(window.next(B, 0, 0, REGION_SIZE));
            assertTrue(window.next(B, 2 * PAGE, 1, REGION_SIZE));
            assertWindow(window, B + 2 * PAGE, B + REGION_SIZE);
            window.touched();
            assertFalse(window.next(B, 3 * PAGE, 1, REGION_SIZE));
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
        void startsAtTheMinDistanceInPagesAdaptivelyAndAtTheMappingSizeForWholeRegions() {
            assertEquals(MIN_DISTANCE, new TouchDistance(settings(true, 0, 0), clock, REGION_SIZE).bytes());
            assertEquals(2 * P, new TouchDistance(settings(true, P + 1, 0, 0), clock, REGION_SIZE).bytes());
            assertEquals(0, new TouchDistance(settings(true, 0, 0, 0), clock, REGION_SIZE).bytes());
            assertEquals(REGION_SIZE, new TouchDistance(settings(true, 2 * REGION_SIZE, 0, 0), clock, REGION_SIZE)
                    .bytes());
            assertEquals(REGION_SIZE, new TouchDistance(settings(false, 0, 0), clock, REGION_SIZE).bytes());
        }

        @Test
        void followsTheRateTimesTheLeadTime() {
            final int mappingSize = 4096 * P;
            final TouchDistance distance = new TouchDistance(settings(true, 0, 0), clock, mappingSize);
            distance.adapt(0);
            //8 pages per 10 us for 20 ms: 800 pages per ms
            advance(distance, 2000, 10 * MICROS);
            assertTrue(distance.bytes() >= 800 * P && distance.bytes() <= 801 * P, "bytes=" + distance.bytes());
            assertEquals(0, distance.bytes() % P);
        }

        @Test
        void staysBetweenTheMinAndMaxDistance() {
            final TouchDistance fast = new TouchDistance(settings(true, 32 * P, 0), clock, REGION_SIZE);
            fast.adapt(0);
            advance(fast, 100, 1);
            assertEquals(32 * P, fast.bytes());
            final TouchDistance slow = new TouchDistance(settings(true, 0, 0), clock, REGION_SIZE);
            slow.adapt(0);
            advance(slow, 100, 9 * MILLIS);
            assertEquals(MIN_DISTANCE, slow.bytes());
            final TouchDistance noMin = new TouchDistance(settings(true, 0, 0, 0), clock, REGION_SIZE);
            noMin.adapt(0);
            advance(noMin, 100, 9 * MILLIS);
            assertEquals(P, noMin.bytes(), "a slow rate still rounds up to a page");
            final TouchDistance maxBelowMin = new TouchDistance(settings(true, 8 * P, 2 * P, 0), clock, REGION_SIZE);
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

        /** Samples at a constant rate and returns the position reached */
        private long constant(final long from, final int samples, final long nanosPerSample) {
            long position = from;
            for (int i = 0; i < samples; i++) {
                position += SAMPLE_BYTES;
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
        void restartsTheSampleAfterAMoveBackOrAPause() {
            assertFalse(sampleAfter(0, 4 * SAMPLE_BYTES));
            assertFalse(sampleAfter(MICROS, 2 * SAMPLE_BYTES), "move back");
            assertFalse(sampleAfter(MICROS, 3 * SAMPLE_BYTES - P));
            assertTrue(sampleAfter(MICROS, 3 * SAMPLE_BYTES));
            final double upperRate = rate.upperRate();
            assertFalse(sampleAfter(ProgressRate.IDLE_NANOS + 1, 5 * SAMPLE_BYTES), "pause");
            assertEquals(upperRate, rate.upperRate());
            assertTrue(sampleAfter(MICROS, 6 * SAMPLE_BYTES));
        }

        @Test
        void convergesToAConstantRate() {
            assertFalse(sampleAfter(0, 0));
            constant(0, 2000, 10 * MICROS);
            final double expected = (double) SAMPLE_BYTES / (10 * MICROS);
            assertEquals(expected, rate.upperRate(), expected * 1e-4);
        }

        @Test
        void estimatesHighWhileTheRateChanges() {
            assertFalse(sampleAfter(0, 0));
            final long position = constant(0, 2000, 10 * MICROS);
            //twice as fast for one half-life
            constant(position, (int) (ProgressRate.HALF_LIFE_NANOS / (5 * MICROS)), 5 * MICROS);
            assertTrue(rate.upperRate() > (double) SAMPLE_BYTES / (5 * MICROS), "upperRate=" + rate.upperRate());
        }
    }

    @Nested
    class Toucher {
        private final MutableMemoryBuffer memory = MemoryBuffers.allocateDirect(REGION_SIZE, P);
        private final FileMapper fileMapper = mock(FileMapper.class);
        private final RegionMapper regionMapper = mock(RegionMapper.class);
        private final AheadToucher toucher = new AheadToucher(settings(true, 0, 0), new TestClock(),
                new RegionMetricsImpl(REGION_SIZE, 0), true, mock(Describable.class),
                new File(System.getProperty("java.io.tmpdir")), CoreConfigurations.defaultErrorListener());

        private void fill() {
            for (int i = 0; i < REGION_SIZE; i += 8) {
                memory.putLong(i, i + 1L);
            }
        }

        private void assertUnchanged() {
            for (int i = 0; i < REGION_SIZE; i += 8) {
                assertEquals(i + 1L, memory.getLong(i), "at " + i);
            }
        }

        @Test
        void touchesNothingWithoutARegion() {
            assertEquals(0, toucher.touch(fileMapper));
        }

        @Test
        void touchesAheadOfThePositionLeavingDataUnchanged() {
            fill();
            toucher.state.regionChanged(8, 0, memory.address(), NULL_POSITION, NULL_ADDRESS, regionMapper);
            assertEquals(1, toucher.touch(fileMapper));
            assertEquals(0, toucher.touch(fileMapper), "touched already");
            toucher.state.moved(P + 8);
            assertEquals(1, toucher.touch(fileMapper), "next page");
            when(fileMapper.syncCount()).thenReturn(1L);
            assertEquals(1, toucher.touch(fileMapper), "after a sync");
            assertEquals(0, toucher.touch(fileMapper));
            toucher.touchHead(memory.address());
            assertUnchanged();
        }

        @Test
        void touchesNothingAheadWithoutMinDistanceUntilAdapted() {
            final AheadToucher noMin = new AheadToucher(settings(true, 0, 0, 0), new TestClock(),
                    new RegionMetricsImpl(REGION_SIZE, 0), true, mock(Describable.class),
                    new File(System.getProperty("java.io.tmpdir")), CoreConfigurations.defaultErrorListener());
            noMin.state.regionChanged(8, 0, memory.address(), NULL_POSITION, NULL_ADDRESS, regionMapper);
            assertEquals(0, noMin.touch(fileMapper));
            noMin.touchHead(memory.address());
        }

        @Test
        void describesItsSettings() {
            final String adaptive = toucher.describeTo(new StringBuilder()).toString();
            assertTrue(adaptive.startsWith("(leadNanos=1000000|min=") && adaptive.endsWith("|chunk=0)"), adaptive);
            final AheadToucher wholeRegions = new AheadToucher(settings(false, 0, 0), new TestClock(),
                    new RegionMetricsImpl(REGION_SIZE, 0), true, mock(Describable.class),
                    new File(System.getProperty("java.io.tmpdir")), CoreConfigurations.defaultErrorListener());
            assertEquals("(retouchAfterSync|chunk=0)", wholeRegions.describeTo(new StringBuilder()).toString());
        }

        @Test
        void createsATouchForAdaptiveAndForWholeWritableRegionsOnDiskOnly() {
            final File disk = new File(System.getProperty("user.dir"), "build");
            assertNotNull(create(TouchAheadMode.ADAPTIVE, true, disk));
            assertNotNull(create(TouchAheadMode.ADAPTIVE, false, disk));
            assertNotNull(create(TouchAheadMode.REGION, true, disk));
            assertNull(create(TouchAheadMode.REGION, false, disk));
            assertNull(create(TouchAheadMode.OFF, true, disk));
            final File shm = new File("/dev/shm");
            if (shm.isDirectory()) {
                assertNull(create(TouchAheadMode.REGION, true, shm));
            }
        }

        private AheadToucher create(final TouchAheadMode mode, final boolean writable, final File file) {
            return AheadToucher.create(mode, new RegionMetricsImpl(REGION_SIZE, 0), writable,
                    mock(Describable.class), file, CoreConfigurations.defaultErrorListener());
        }
    }
}
