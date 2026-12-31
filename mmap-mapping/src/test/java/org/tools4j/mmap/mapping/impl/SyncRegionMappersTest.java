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
package org.tools4j.mmap.mapping.impl;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.MockitoAnnotations;
import org.mockito.verification.VerificationMode;
import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;
import org.tools4j.mmap.mapping.api.DynamicMapping;
import org.tools4j.mmap.mapping.api.DynamicMutableMapping;
import org.tools4j.mmap.mapping.api.RegionMetrics;
import org.tools4j.mmap.mapping.unsafe.FileMapper;
import org.tools4j.mmap.mapping.unsafe.MappingMode;
import org.tools4j.mmap.mapping.unsafe.RegionMapper;
import org.tools4j.mmap.mapping.unsafe.RegionMappers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_ADDRESS;
import static org.tools4j.mmap.mapping.unsafe.MappingMode.MAP_OR_CREATE;

/**
 * Unit test for {@link org.tools4j.mmap.mapping.unsafe.SyncRegionMapper SyncRegionMapper} with ring and LRU caches,
 * created through {@link RegionMappers}.
 */
@SuppressWarnings("JavadocReference")
public class SyncRegionMappersTest {
    private static final int MAX_CACHE_SIZE = 4;//see parameterized test params
    private static final int MAX_DATA_LENGTH = (int)((1 + 2*MAX_CACHE_SIZE) * Constants.REGION_SIZE_GRANULARITY);
    @Mock
    private FileMapper fileMapper;

    private InOrder inOrder;

    private RegionMapper regionMapper;

    private final int regionSize = (int)Constants.REGION_SIZE_GRANULARITY;
    private final RegionMetrics regionMetrics = new RegionMetricsImpl(regionSize, false, regionSize, false);

    @BeforeEach
    public void setUp() {
        MockitoAnnotations.openMocks(this);
        final MutableMemoryBuffer data = MemoryBuffers.allocateDirect(MAX_DATA_LENGTH);
        when(fileMapper.map(anyLong(), eq((long) regionSize), any(MappingMode.class))).thenAnswer(invocation -> {
            final long position = invocation.getArgument(0);
            if (position < 0 || position >= MAX_DATA_LENGTH || (position % regionSize) != 0) {
                return NULL_ADDRESS;
            }
            return data.address() + position;
        });
        inOrder = Mockito.inOrder(fileMapper);
    }

    @AfterEach
    public void cleanup() {
        regionMapper.close();
    }

    @Test
    public void mapsWithoutPreTouch() {
        regionMapper = RegionMappers.createSyncRegionMapper(fileMapper, regionMetrics);
        regionMapper.map(0, MAP_OR_CREATE);
        verify(fileMapper).map(0L, regionSize, MAP_OR_CREATE);
    }

    @ParameterizedTest(name = "cacheSize={0}, lruCacheSize={1}, deferUnmapping={2}")
    @CsvSource(delimiter = '|', value = {
            //cacheSize | lruCacheSize | deferUnmapping
            "     1     |      0       |      false     ",
            "     4     |      0       |      true      ",
            "     1     |      2       |      false     ",
            "     4     |      2       |      true      "
    })
    public void mappingErrorPropagatesAndKeepsPreviousPosition(final int cacheSize,
                                                               final int lruCacheSize,
                                                               final boolean deferUnmapping) {
        //given
        regionMapper = RegionMappers.createSyncRegionMapper(fileMapper, regionMetrics, cacheSize, lruCacheSize,
                deferUnmapping);
        final DynamicMutableMapping region = new DynamicMappingImpl(regionMapper, true);
        final long failingRegionPosition = 2L * regionSize;
        final IllegalStateException error = new IllegalStateException("test mapping error");
        doThrow(error).when(fileMapper).map(eq(failingRegionPosition), eq((long) regionSize), any(MappingMode.class));
        region.moveTo(8);
        region.buffer().putLong(0, 42);

        //when + then
        for (int i = 0; i < 2; i++) {
            assertSame(error, assertThrows(IllegalStateException.class,
                    () -> region.moveTo(failingRegionPosition + 8)));
            assertEquals(8, region.position());
            assertEquals(42, region.buffer().getLong(0));
        }

        //when - moving elsewhere still works
        assertTrue(region.moveTo(regionSize));

        //then
        assertEquals(regionSize, region.position());
    }

    @ParameterizedTest(name = "cacheSize={0}, deferUnmapping={1}")
    @CsvSource(delimiter = '|', value = {
            //cacheSize | deferUnmapping
            "     1     |      false     ",
            "     2     |      false     ",
            "     4     |      false     ",
            "     1     |      true      ",
            "     2     |      true      ",
            "     4     |      true      "
    })
    public void map_and_access_data(final int cacheSize, final boolean deferUnmapping) {
        //given
        final int lruCacheSize = 0;
        regionMapper = new LoggingRegionMapper(RegionMappers.createSyncRegionMapper(fileMapper, regionMetrics,
                cacheSize, lruCacheSize, deferUnmapping));
        final long position = 456;
        final int positionInRegion = (int) (position % regionSize);
        final long regionStartPosition = position - positionInRegion;
        final DynamicMapping region = new DynamicMappingImpl(regionMapper, true);

        //when
        region.moveTo(position);

        //then
        inOrder.verify(fileMapper, once()).map(eq(regionStartPosition), eq((long) regionSize), any(MappingMode.class));
        assertEquals(position, region.position());
        assertEquals(regionSize - positionInRegion, region.bytesAvailable());

        //when - wrap again within the same region
        final int offset = 4;
        region.moveTo(regionStartPosition + offset, DynamicMapping.STRETCH_LENGTH);

        //then
        inOrder.verify(fileMapper, never()).map(anyLong(), anyLong(), any(MappingMode.class));
        assertEquals(regionStartPosition + offset, region.position());
        assertEquals(regionSize - offset, region.bytesAvailable());

        //when - wrap again at region start
        region.moveTo(regionStartPosition, DynamicMapping.STRETCH_LENGTH);

        //then
        inOrder.verify(fileMapper, never()).map(anyLong(), anyLong(), any(MappingMode.class));
        assertEquals(regionStartPosition, region.position());
        assertEquals(regionSize, region.bytesAvailable());

        //when - close, causes unmap
        final long address = region.address();
        region.close();

        //then
        inOrder.verify(fileMapper, once()).unmap(regionStartPosition, address, regionSize);
        inOrder.verify(fileMapper, never()).map(anyLong(), anyLong(), any(MappingMode.class));
    }

    @ParameterizedTest(name = "cacheSize={0}, deferUnmapping={1}")
    @CsvSource(delimiter = '|', value = {
            //cacheSize | deferUnmapping
            "     1     |      false     ",
            "     2     |      false     ",
            "     4     |      false     ",
            "     1     |      true      ",
            "     2     |      true      ",
            "     4     |      true      "
    })
    public void map_and_unmap(final int cacheSize, final boolean deferUnmapping) {
        //given
        final int lruCacheSize = 0;
        regionMapper = new LoggingRegionMapper(RegionMappers.createSyncRegionMapper(fileMapper, regionMetrics,
                cacheSize, lruCacheSize, deferUnmapping));
        final long position = 456;
        final int positionInRegion = (int) (position % regionSize);
        final long regionStartPosition = position - positionInRegion;
        final DynamicMapping region = new DynamicMappingImpl(regionMapper, true);

        //when
        region.moveTo(position);

        //then
        inOrder.verify(fileMapper, once()).map(eq(regionStartPosition), eq((long) regionSize), any(MappingMode.class));

        //when - map again within the same region and check if had been mapped
        region.moveTo(regionStartPosition);

        //then
        inOrder.verify(fileMapper, never()).map(anyLong(), anyLong(), any(MappingMode.class));

        //when - close to unmap
        long address = region.address();
        region.close();

        //then
        inOrder.verify(fileMapper, once()).unmap(regionStartPosition, address, regionSize);

        //when - close again should have no effect
        region.close();
        region.close();

        //then
        inOrder.verify(fileMapper, never()).unmap(anyLong(), anyLong(), anyLong());
        inOrder.verify(fileMapper, never()).map(anyLong(), anyLong(), any(MappingMode.class));
    }

    @ParameterizedTest(name = "cacheSize={0}, deferUnmapping={1}")
    @CsvSource(delimiter = '|', value = {
            //cacheSize | deferUnmapping
            "     1     |      false     ",
            "     2     |      false     ",
            "     4     |      false     ",
            "     1     |      true      ",
            "     2     |      true      ",
            "     4     |      true      "
    })
    public void map_and_remap(final int cacheSize, final boolean deferUnmapping) {
        //given
        final int lruCacheSize = 0;
        regionMapper = new LoggingRegionMapper(RegionMappers.createSyncRegionMapper(fileMapper, regionMetrics,
                cacheSize, lruCacheSize, deferUnmapping));
        final long position = 456;
        final int offset = (int) (position % regionSize);
        final long regionStartPosition = position - offset;
        final DynamicMapping region = new DynamicMappingImpl(regionMapper, true);
        long unmapAddress;

        //when
        region.moveTo(position);

        //then
        inOrder.verify(fileMapper, once()).map(eq(regionStartPosition), eq((long) regionSize), any(MappingMode.class));

        //when
        unmapAddress = region.address() - offset;
        region.moveTo(regionStartPosition + regionSize + offset);

        //then
        final long nextRegionStartPosition = regionStartPosition + regionSize;
        inOrder.verify(fileMapper, once()).map(eq(nextRegionStartPosition), eq((long) regionSize), any(MappingMode.class));
        if (cacheSize > 1 && deferUnmapping) {
            inOrder.verify(fileMapper, never()).unmap(anyLong(), anyLong(), anyLong());
        } else {
            inOrder.verify(fileMapper, once()).unmap(regionStartPosition, unmapAddress, regionSize);
        }

        //when - map previous region, causing current to unmap
        unmapAddress = region.address() - offset;
        final long prevRegionStartPosition = nextRegionStartPosition - regionSize;
        region.moveTo(prevRegionStartPosition);

        //then
        if (cacheSize > 1 && deferUnmapping) {
            //already mapped from before, still in ring cache
            inOrder.verify(fileMapper, never()).map(anyLong(), anyLong(), any(MappingMode.class));
            inOrder.verify(fileMapper, never()).unmap(anyLong(), anyLong(), anyLong());
        } else {
            inOrder.verify(fileMapper, once()).map(eq(prevRegionStartPosition), eq((long) regionSize), any(MappingMode.class));
            inOrder.verify(fileMapper, once()).unmap(nextRegionStartPosition, unmapAddress, regionSize);
        }

        //when - map region so that it falls into cache entry 0
        final long lastRegionPosition = 2L * cacheSize * regionSize;
        region.moveTo(lastRegionPosition);

        //then
        inOrder.verify(fileMapper, once()).map(eq(lastRegionPosition), eq((long) regionSize), any(MappingMode.class));
        inOrder.verify(fileMapper, once()).unmap(eq(prevRegionStartPosition), anyLong(), eq((long) regionSize));
    }

    private static VerificationMode once() {
        return Mockito.times(1);
    }


    @Test
    public void syncRegionMapsTemporarilyIfRegionExists() {
        regionMapper = RegionMappers.createSyncRegionMapper(fileMapper, regionMetrics);
        final MutableMemoryBuffer data = MemoryBuffers.allocateDirect(regionSize);
        when(fileMapper.map(regionSize, regionSize, MappingMode.MAP_IF_EXISTS)).thenReturn(data.address());
        when(fileMapper.map(2L * regionSize, regionSize, MappingMode.MAP_IF_EXISTS)).thenReturn(NULL_ADDRESS);

        assertEquals(2L * regionSize, regionMapper.syncRegion(regionSize, 8, 16), "next region");
        inOrder.verify(fileMapper).map(regionSize, regionSize, MappingMode.MAP_IF_EXISTS);
        inOrder.verify(fileMapper).sync(regionSize, data.address(), 8, 16);
        inOrder.verify(fileMapper).unmap(regionSize, data.address(), regionSize);

        when(fileMapper.nextFilePosition(2L * regionSize)).thenReturn(4L * regionSize);
        assertEquals(4L * regionSize, regionMapper.syncRegion(2L * regionSize, 8, 16), "next file");
        inOrder.verify(fileMapper).map(2L * regionSize, regionSize, MappingMode.MAP_IF_EXISTS);
        inOrder.verify(fileMapper).nextFilePosition(2L * regionSize);
        verify(fileMapper, never()).sync(eq(2L * regionSize), anyLong(), anyInt(), anyInt());
        verify(fileMapper, never()).unmap(eq(2L * regionSize), anyLong(), anyLong());
    }
}
