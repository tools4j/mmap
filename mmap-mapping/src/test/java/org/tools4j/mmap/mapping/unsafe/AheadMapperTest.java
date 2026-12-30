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

import org.junit.jupiter.api.Test;
import org.tools4j.mmap.mapping.impl.RegionMetricsImpl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.tools4j.mmap.mapping.unsafe.MappingMode.MAP_IF_EXISTS;
import static org.tools4j.mmap.mapping.unsafe.MappingMode.MAP_OR_CREATE;

/**
 * Unit test for {@link AheadMapper}, requester and runtime thread side on the test thread.
 */
class AheadMapperTest {

    private static final int REGION_SIZE = 1 << 16;
    private static final long BASE_ADDRESS = 1L << 40;

    private final FileMapper fileMapper = mock(FileMapper.class);
    private final AheadMapper.MappedCallback onMapped = mock(AheadMapper.MappedCallback.class);

    private AheadMapper aheadMapper(final int mapAhead, final int slots) {
        when(fileMapper.mappingLimit()).thenReturn(Long.MAX_VALUE);
        when(fileMapper.map(anyLong(), eq((long) REGION_SIZE), any(MappingMode.class)))
                .thenAnswer(invocation -> address(invocation.getArgument(0)));
        return new AheadMapper(new SyncRegionMapper(fileMapper,
                new RegionMetricsImpl(REGION_SIZE, false, REGION_SIZE, false)),
                self -> self, mapAhead, slots);
    }

    private static long address(final long position) {
        return BASE_ADDRESS + position;
    }

    private static long region(final int index) {
        return (long) index * REGION_SIZE;
    }

    /** Maps what was requested on the runtime side, returning the number of slots handed back */
    private int mapRequested(final AheadMapper mapper) {
        int handedBack = 0;
        while (mapper.mapRequested(fileMapper, onMapped) > 0) {
            handedBack++;
        }
        return handedBack;
    }

    @Test
    void handsRegionsMappedAheadOverToTheRequester() {
        final AheadMapper mapper = aheadMapper(2, 0);
        assertEquals(address(0), mapper.map(0, MAP_OR_CREATE));
        assertEquals(2, mapRequested(mapper));
        verify(onMapped).onMapped(region(1), address(region(1)));
        verify(onMapped).onMapped(region(2), address(region(2)));
        assertEquals(address(region(1)), mapper.map(region(1), MAP_OR_CREATE));
        assertEquals(address(region(2)), mapper.map(region(2), MAP_OR_CREATE));
        verify(fileMapper, times(1)).map(region(1), REGION_SIZE, MAP_OR_CREATE);
        verify(fileMapper, times(1)).map(region(2), REGION_SIZE, MAP_OR_CREATE);
        assertEquals("(async=2|sync=1|busy=0)", mapper.describeStatisticsTo(new StringBuilder()).toString());
    }

    @Test
    void requestsRegionsBelowOnBackwardAccess() {
        final AheadMapper mapper = aheadMapper(2, 0);
        assertEquals(address(region(5)), mapper.map(region(5), MAP_OR_CREATE));
        assertEquals(2, mapRequested(mapper));
        verify(onMapped).onMapped(region(4), address(region(4)));
        verify(onMapped).onMapped(region(3), address(region(3)));
    }

    @Test
    void requestsNothingOnRandomAccessOrMappingOnlyWhatExists() {
        final AheadMapper mapper = aheadMapper(2, 0);
        assertEquals(address(region(3)), mapper.map(region(3), MAP_IF_EXISTS));
        assertEquals(0, mapRequested(mapper));
        assertEquals(address(0), mapper.map(0, MAP_OR_CREATE));
        assertEquals(2, mapRequested(mapper));
        assertEquals(address(region(7)), mapper.map(region(7), MAP_OR_CREATE));
        assertEquals(0, mapRequested(mapper));
    }

    @Test
    void failedMapHandsSlotBackUnmappedAndRequesterMapsSynchronously() {
        final AheadMapper mapper = aheadMapper(1, 0);
        when(fileMapper.map(region(1), REGION_SIZE, MAP_OR_CREATE))
                .thenThrow(new IllegalStateException("mapping failed"))
                .thenReturn(address(region(1)));
        assertEquals(address(0), mapper.map(0, MAP_OR_CREATE));
        assertEquals(1, mapRequested(mapper));
        verify(onMapped, never()).onMapped(anyLong(), anyLong());
        assertEquals(address(region(1)), mapper.map(region(1), MAP_OR_CREATE));
        verify(fileMapper, times(2)).map(region(1), REGION_SIZE, MAP_OR_CREATE);
    }

    @Test
    void unmapsRegionLeftInSlotWhenMappingTheNextRequest() {
        final AheadMapper mapper = aheadMapper(1, 1);
        assertEquals(address(0), mapper.map(0, MAP_OR_CREATE));
        assertEquals(1, mapRequested(mapper));
        //random access, then sequential again: the next request reuses the slot holding region 1
        assertEquals(address(region(5)), mapper.map(region(5), MAP_OR_CREATE));
        assertEquals(address(region(6)), mapper.map(region(6), MAP_OR_CREATE));
        assertEquals(1, mapRequested(mapper));
        verify(fileMapper).unmap(region(1), address(region(1)), REGION_SIZE);
        verify(onMapped).onMapped(region(7), address(region(7)));
    }

    @Test
    void closeUnmapsRegionsMappedAhead() {
        final AheadMapper mapper = aheadMapper(2, 0);
        assertEquals(address(0), mapper.map(0, MAP_OR_CREATE));
        assertEquals(2, mapRequested(mapper));
        mapper.close();
        verify(fileMapper).unmap(region(1), address(region(1)), REGION_SIZE);
        verify(fileMapper).unmap(region(2), address(region(2)), REGION_SIZE);
        verify(fileMapper).close();
    }
}
