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
import org.tools4j.mmap.mapping.impl.RegionMetricsImpl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.tools4j.mmap.mapping.unsafe.MappingMode.MAP_OR_CREATE;

/**
 * Unit test for {@link AheadTask}.
 */
class AheadTaskTest {

    private static final int REGION_SIZE = 1 << 16;
    private static final long BASE_ADDRESS = 1L << 40;

    private final FileMapper fileMapper = mock(FileMapper.class);
    private final AheadMapper aheadMapper = aheadMapper();

    private AheadMapper aheadMapper() {
        when(fileMapper.mappingLimit()).thenReturn(Long.MAX_VALUE);
        when(fileMapper.map(anyLong(), eq((long) REGION_SIZE), any(MappingMode.class)))
                .thenAnswer(invocation -> address(invocation.getArgument(0)));
        return new AheadMapper(new SyncRegionMapper(fileMapper,
                new RegionMetricsImpl(REGION_SIZE, false, REGION_SIZE, false)),
                self -> self, 2, 0);
    }

    private static long address(final long position) {
        return BASE_ADDRESS + position;
    }

    private static long region(final int index) {
        return (long) index * REGION_SIZE;
    }

    /** Executes the task until idle, returning the work done */
    private static int executeAll(final AheadTask task) {
        int work = 0;
        for (int done; (done = task.execute()) > 0; ) {
            work += done;
        }
        return work;
    }

    @Test
    void mapsAheadThenTouchesThroughTheToucher() {
        final AheadToucher toucher = mock(AheadToucher.class);
        final AheadMapper.MappedCallback callback = mock(AheadMapper.MappedCallback.class);
        when(toucher.mappedCallback()).thenReturn(callback);
        when(toucher.touch(fileMapper)).thenReturn(1, 0);
        final AheadTask task = new AheadTask(fileMapper, aheadMapper, toucher);
        assertEquals(address(0), aheadMapper.map(0, MAP_OR_CREATE));
        assertEquals(3, executeAll(task));
        verify(callback).onMapped(region(1), address(region(1)));
        verify(callback).onMapped(region(2), address(region(2)));
    }

    @Test
    void mapsWindowsAheadAndTouchesThemFromTheirRegionStart() {
        final FileMapper windowFileMapper = mock(FileMapper.class);
        when(windowFileMapper.mappingLimit()).thenReturn(Long.MAX_VALUE);
        when(windowFileMapper.map(anyLong(), anyLong(), any(MappingMode.class)))
                .thenAnswer(invocation -> address(invocation.getArgument(0)));
        final AheadMapper windowMapper = new AheadMapper(new SyncRegionMapper(windowFileMapper,
                new RegionMetricsImpl(REGION_SIZE, true, 2L * REGION_SIZE, false)), self -> self, 2, 0);
        final AheadToucher toucher = mock(AheadToucher.class);
        final AheadMapper.MappedCallback callback = mock(AheadMapper.MappedCallback.class);
        when(toucher.mappedCallback()).thenReturn(callback);
        final AheadTask task = new AheadTask(windowFileMapper, windowMapper, toucher);
        assertEquals(address(0), windowMapper.map(0, MAP_OR_CREATE));
        executeAll(task);
        verify(windowFileMapper).map(region(0), 2L * REGION_SIZE, MAP_OR_CREATE);
        verify(windowFileMapper).map(region(1), REGION_SIZE, MAP_OR_CREATE);
        verify(windowFileMapper).map(region(2), 2L * REGION_SIZE, MAP_OR_CREATE);
        verify(callback).onMapped(region(1), address(region(1)));
        verify(callback).onMapped(region(2), address(region(2)));
    }

    @Test
    void mapsAheadWithoutToucher() {
        final AheadTask task = new AheadTask(fileMapper, aheadMapper, null);
        assertEquals(address(0), aheadMapper.map(0, MAP_OR_CREATE));
        assertEquals(2, executeAll(task));
        verify(fileMapper).map(region(1), REGION_SIZE, MAP_OR_CREATE);
        verify(fileMapper).map(region(2), REGION_SIZE, MAP_OR_CREATE);
    }
}
