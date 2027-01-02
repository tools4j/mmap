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
import org.tools4j.mmap.core.base.Describable;
import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;
import org.tools4j.mmap.core.config.CoreConfigurations;
import org.tools4j.mmap.mapping.config.PreTouchMethod;
import org.tools4j.mmap.mapping.impl.RegionMetricsImpl;
import org.tools4j.mmap.mapping.unsafe.WindowToucher.TouchWindow;

import java.io.File;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.longThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.tools4j.mmap.core.unsafe.Pages.PAGE_SIZE;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_ADDRESS;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_POSITION;

/**
 * Unit test for {@link WindowToucher}.
 */
class WindowToucherTest {

    private static final long P = PAGE_SIZE;
    private static final int REGION_SIZE = 64 * PAGE_SIZE;
    private static final long A = 1L << 40;
    private static final long B = 2L << 40;

    @Nested
    class Window {
        private TouchWindow window(final boolean touchedWhole, final long chunk) {
            return new TouchWindow(touchedWhole, (int) chunk, 0, REGION_SIZE);
        }

        /** Moves the window to a page of region 1 at address A, or of region 2 at address B */
        private boolean next(final TouchWindow window, final long address, final long page, final long sync,
                             final long distance) {
            final long position = (address == A ? REGION_SIZE : 2L * REGION_SIZE) + page;
            return window.next(address, position, page, sync, (int) distance);
        }

        private void assertWindow(final TouchWindow window, final long start, final long end) {
            assertEquals(start, window.start(), "start");
            assertEquals(end, window.end(), "end");
        }

        @Test
        void touchesFromThePageAfterThePositionsUpToTheDistanceOnce() {
            final TouchWindow window = window(false, 0);
            assertTrue(next(window, A, 2 * P, 0, 4 * P));
            assertWindow(window, A + 3 * P, A + 7 * P);
            window.touched();
            assertFalse(next(window, A, 2 * P, 0, 4 * P));
            assertTrue(next(window, A, 3 * P, 0, 4 * P));
            assertWindow(window, A + 7 * P, A + 8 * P);
        }

        @Test
        void touchesNothingAheadWithoutDistance() {
            final TouchWindow window = window(false, 0);
            assertFalse(next(window, A, 2 * P, 0, 0));
            assertTrue(next(window, A, 2 * P, 0, P));
            assertWindow(window, A + 3 * P, A + 4 * P);
        }

        @Test
        void offersPagesAgainUntilTouched() {
            final TouchWindow window = window(false, 0);
            assertTrue(next(window, A, 0, 0, 4 * P));
            assertTrue(next(window, A, 0, 0, 4 * P));
            assertWindow(window, A + P, A + 5 * P);
        }

        @Test
        void touchesAtMostAChunkAtATime() {
            final TouchWindow window = window(false, 2 * P);
            assertTrue(next(window, A, 0, 0, 8 * P));
            assertWindow(window, A + P, A + 3 * P);
            window.touched();
            assertTrue(next(window, A, 0, 0, 8 * P));
            assertWindow(window, A + 3 * P, A + 5 * P);
        }

        @Test
        void startsAnewInANewRegion() {
            final TouchWindow window = window(false, 0);
            assertTrue(next(window, A, 2 * P, 0, 4 * P));
            window.touched();
            assertTrue(next(window, B, 2 * P, 0, 4 * P));
            assertWindow(window, B + 3 * P, B + 7 * P);
        }

        @Test
        void startsAnewFromThePositionsPageAfterASync() {
            final TouchWindow window = window(false, 0);
            assertTrue(next(window, A, 2 * P, 0, 4 * P));
            window.touched();
            assertTrue(next(window, A, 2 * P, 1, 4 * P));
            assertWindow(window, A + 2 * P, A + 7 * P);
            window.touched();
            assertFalse(next(window, A, 2 * P, 1, 4 * P));
        }

        @Test
        void endsAtTheEndOfTheMapping() {
            final TouchWindow window = window(false, 0);
            assertTrue(next(window, A, REGION_SIZE - 2 * P, 0, 8 * P));
            assertWindow(window, A + REGION_SIZE - P, A + REGION_SIZE);
            window.touched();
            assertFalse(next(window, A, REGION_SIZE - P, 0, 8 * P));
        }

        @Test
        void touchesTheDistanceBeforeThePositionsPageMovingBackward() {
            final TouchWindow window = window(false, 0);
            assertTrue(next(window, A, 8 * P, 0, 4 * P));
            window.touched();
            assertTrue(next(window, A, 6 * P, 0, 4 * P), "move back");
            assertWindow(window, A + 2 * P, A + 6 * P);
            window.touched();
            assertFalse(next(window, A, 6 * P, 0, 4 * P));
            assertTrue(next(window, A, 5 * P, 0, 4 * P));
            assertWindow(window, A + P, A + 2 * P);
        }

        @Test
        void startsAnewWhenTurningForwardAgain() {
            final TouchWindow window = window(false, 0);
            assertTrue(next(window, A, 8 * P, 0, 4 * P));
            assertTrue(next(window, A, 6 * P, 0, 4 * P));
            window.touched();
            assertTrue(next(window, A, 7 * P, 0, 4 * P));
            assertWindow(window, A + 8 * P, A + 12 * P);
        }

        @Test
        void touchesAtMostAChunkAtATimeMovingBackward() {
            final TouchWindow window = window(false, 2 * P);
            assertTrue(next(window, A, 10 * P, 0, 4 * P));
            assertTrue(next(window, A, 8 * P, 0, 4 * P));
            assertWindow(window, A + 6 * P, A + 8 * P);
            window.touched();
            assertTrue(next(window, A, 8 * P, 0, 4 * P));
            assertWindow(window, A + 4 * P, A + 6 * P);
        }

        @Test
        void endsAtTheStartOfTheMappingMovingBackward() {
            final TouchWindow window = window(false, 0);
            assertTrue(next(window, A, 10 * P, 0, 4 * P));
            assertTrue(next(window, A, 2 * P, 0, 4 * P));
            assertWindow(window, A, A + 2 * P);
            window.touched();
            assertFalse(next(window, A, P, 0, 4 * P));
        }

        @Test
        void includesThePositionsPageAfterASyncMovingBackward() {
            final TouchWindow window = window(false, 0);
            assertTrue(next(window, A, 10 * P, 0, 4 * P));
            assertTrue(next(window, A, 6 * P, 1, 4 * P));
            assertWindow(window, A + 2 * P, A + 7 * P);
        }

        @Test
        void wholeRegionsTouchOnlyAfterASyncToTheEndOfTheMapping() {
            final TouchWindow window = window(true, 0);
            assertFalse(next(window, A, 2 * P, 0, REGION_SIZE));
            assertFalse(next(window, B, 0, 0, REGION_SIZE));
            assertTrue(next(window, B, 2 * P, 1, REGION_SIZE));
            assertWindow(window, B + 2 * P, B + REGION_SIZE);
            window.touched();
            assertFalse(next(window, B, 3 * P, 1, REGION_SIZE));
        }

        @Test
        void wholeRegionsTouchOnlyAfterASyncToTheStartOfTheMappingMovingBackward() {
            final TouchWindow window = window(true, 0);
            assertFalse(next(window, B, 8 * P, 0, REGION_SIZE));
            assertFalse(next(window, B, 6 * P, 0, REGION_SIZE), "move back");
            assertTrue(next(window, B, 5 * P, 1, REGION_SIZE));
            assertWindow(window, B, B + 6 * P);
            window.touched();
            assertFalse(next(window, B, 4 * P, 1, REGION_SIZE));
        }
    }

    @Nested
    class Toucher {
        private final MutableMemoryBuffer memory = MemoryBuffers.allocateDirect(REGION_SIZE, PAGE_SIZE);
        private final FileMapper fileMapper = mock(FileMapper.class);
        private final RegionMapper regionMapper = mock(RegionMapper.class);
        private final WindowToucher toucher = new WindowToucher(position -> 4 * PAGE_SIZE, false, 0, 0,
                new RegionMetricsImpl(REGION_SIZE, false, REGION_SIZE, false),
                new PageToucher(PreTouchMethod.AUTO, true,
                mock(Describable.class), new File(System.getProperty("java.io.tmpdir")),
                CoreConfigurations.defaultErrorListener()));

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
        void touchesAheadOfThePositionInBothDirectionsLeavingDataUnchanged() {
            fill();
            toucher.state().regionChanged(8, 0, memory.address(), false, NULL_POSITION, NULL_ADDRESS, regionMapper);
            assertEquals(1, toucher.touch(fileMapper));
            assertEquals(0, toucher.touch(fileMapper), "touched already");
            toucher.state().moved(P + 8);
            assertEquals(1, toucher.touch(fileMapper), "next page");
            when(fileMapper.syncCount()).thenReturn(1L);
            assertEquals(1, toucher.touch(fileMapper), "after a sync");
            assertEquals(0, toucher.touch(fileMapper));
            toucher.state().moved(REGION_SIZE - P);
            assertEquals(0, toucher.touch(fileMapper), "end of the mapping");
            toucher.state().moved(REGION_SIZE - 3 * P);
            assertEquals(1, toucher.touch(fileMapper), "backward");
            assertEquals(0, toucher.touch(fileMapper));
            assertUnchanged();
        }

        /** Places a toucher touching a whole region ahead and 4 pages past its end 3 pages before the region end */
        private WindowToucher overlapToucher(final PageToucher pageToucher, final boolean overlap) {
            final WindowToucher windowToucher = new WindowToucher(position -> REGION_SIZE, false, 0, (int) (4 * P),
                    new RegionMetricsImpl(REGION_SIZE, true, 4L * REGION_SIZE, false), pageToucher);
            windowToucher.state().regionChanged(REGION_SIZE + REGION_SIZE - 3 * P, REGION_SIZE, A, overlap,
                    NULL_POSITION, NULL_ADDRESS, regionMapper);
            return windowToucher;
        }

        @Test
        void touchesTheOverlapPastTheRegionEnd() {
            final PageToucher pageToucher = mock(PageToucher.class);
            final WindowToucher windowToucher = overlapToucher(pageToucher, true);
            assertEquals(1, windowToucher.touch(fileMapper));
            assertEquals(0, windowToucher.touch(fileMapper), "touched already");
            verify(pageToucher).touch(A + REGION_SIZE - 2 * P, 6 * P);
        }

        @Test
        void touchesNotBeyondTheMappingOfARegionMappedAlone() {
            final PageToucher pageToucher = mock(PageToucher.class);
            final WindowToucher windowToucher = overlapToucher(pageToucher, false);
            assertEquals(1, windowToucher.touch(fileMapper));
            assertEquals(0, windowToucher.touch(fileMapper), "only the overlap left, beyond the mapping");
            assertEquals(0, windowToucher.touch(fileMapper), "not tried again");
            verify(pageToucher).touch(A + REGION_SIZE - 2 * P, 2 * P);
            verify(pageToucher, never()).touch(anyLong(), longThat(bytes -> bytes != 2 * P));
        }

        @Test
        void describesItsChunk() {
            assertEquals("chunk=0", toucher.toString());
        }
    }
}
