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

import org.junit.jupiter.api.Test;
import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;
import org.tools4j.mmap.mapping.impl.RegionMetricsImpl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.tools4j.mmap.core.unsafe.Pages.PAGE_SIZE;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_ADDRESS;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_POSITION;

/**
 * Unit test for {@link RegionAheadToucher}.
 */
class RegionAheadToucherTest {

    private static final int REGION_SIZE = 64 * PAGE_SIZE;
    private static final long A = 1L << 40;
    private static final long B = 2L << 40;

    private final PageToucher pageToucher = mock(PageToucher.class);
    private final FileMapper fileMapper = mock(FileMapper.class);

    private RegionAheadToucher toucher(final boolean retouchesAfterSync) {
        return new RegionAheadToucher(retouchesAfterSync, 0, 0,
                new RegionMetricsImpl(REGION_SIZE, false, REGION_SIZE, false), pageToucher);
    }

    @Test
    void touchesEveryRegionMappedAheadWholeInEitherDirection() {
        final AheadMapper.MappedCallback callback = toucher(false).mappedCallback();
        callback.onMapped(2L * REGION_SIZE, A);
        callback.onMapped(REGION_SIZE, B);
        callback.onMapped(2L * REGION_SIZE, A);
        verify(pageToucher, times(2)).touch(A, REGION_SIZE);
        verify(pageToucher).touch(B, REGION_SIZE);
    }

    @Test
    void touchesTheOverlapPastTheRegionEndWithinTheMapping() {
        final AheadMapper.MappedCallback callback = new RegionAheadToucher(false, 0, 4 * PAGE_SIZE,
                new RegionMetricsImpl(REGION_SIZE, true, 4L * REGION_SIZE, false), pageToucher).mappedCallback();
        callback.onMapped(REGION_SIZE, A);
        callback.onMapped(3L * REGION_SIZE, B);
        verify(pageToucher).touch(A, REGION_SIZE + 4L * PAGE_SIZE);
        verify(pageToucher).touch(B, REGION_SIZE);
    }

    @Test
    void touchesNothingAheadOfThePositionUnlessRetouchingAfterSyncs() {
        final RegionAheadToucher once = toucher(false);
        assertNull(once.state());
        assertEquals(0, once.touch(fileMapper));
    }

    @Test
    void touchesTheRequestersRegionAgainAfterASync() {
        final MutableMemoryBuffer memory = MemoryBuffers.allocateDirect(REGION_SIZE, PAGE_SIZE);
        final RegionAheadToucher retouching = toucher(true);
        final TouchAheadState state = retouching.state();
        assertNotNull(state);
        state.regionChanged(8, 0, memory.address(), false, NULL_POSITION, NULL_ADDRESS, mock(RegionMapper.class));
        assertEquals(0, retouching.touch(fileMapper), "touched as mapped ahead");
        when(fileMapper.syncCount()).thenReturn(1L);
        assertEquals(1, retouching.touch(fileMapper), "after a sync");
        verify(pageToucher).touch(memory.address(), REGION_SIZE);
    }

    @Test
    void describesWhetherItRetouchesAfterSyncs() {
        assertEquals("(whole)", toucher(false).toString());
        assertEquals("(whole|retouchAfterSync|chunk=0)", toucher(true).toString());
    }
}
