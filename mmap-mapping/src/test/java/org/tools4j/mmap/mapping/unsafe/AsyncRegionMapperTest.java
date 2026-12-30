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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;
import org.tools4j.mmap.core.config.CoreConfigurations;
import org.tools4j.mmap.mapping.api.AsyncRuntime;
import org.tools4j.mmap.mapping.api.AsyncRuntime.Recurring;
import org.tools4j.mmap.mapping.config.MappingConfigurations;
import org.tools4j.mmap.mapping.config.TouchAheadMode;
import org.tools4j.mmap.mapping.impl.Constants;

import org.tools4j.mmap.mapping.impl.RegionMetricsImpl;
import java.io.File;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.longThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_ADDRESS;
import static org.tools4j.mmap.mapping.unsafe.MappingMode.MAP_IF_EXISTS;
import static org.tools4j.mmap.mapping.unsafe.MappingMode.MAP_OR_CREATE;

/**
 * Unit test for {@link AsyncRegionMapper} mapping ahead at the file mapper's mapping limit and when mapping
 * fails; the async mapper is executed by the test thread.
 */
class AsyncRegionMapperTest {

    private static final int REGION_SIZE = (int) Constants.REGION_SIZE_GRANULARITY;
    private static final int REGIONS = 4;

    private final MutableMemoryBuffer data = MemoryBuffers.allocateDirect((REGIONS + 1) * REGION_SIZE, REGION_SIZE);
    private final List<Recurring> recurring = new ArrayList<>();
    private final FileMapper fileMapper = mock(FileMapper.class);
    private AsyncRegionMapper regionMapper;

    private RegionMapper regionMapper(final long mappingLimit, final int mapAhead, final int mapAheadCacheSize) {
        return regionMapper(mappingLimit, mapAhead, mapAheadCacheSize, false, TouchAheadMode.REGION);
    }

    private RegionMapper regionMapper(final long mappingLimit,
                                      final int mapAhead,
                                      final int mapAheadCacheSize,
                                      final boolean overlap,
                                      final TouchAheadMode touchAheadMode) {
        final AsyncRuntime asyncRuntime = mock(AsyncRuntime.class);
        doAnswer(invocation -> recurring.add(invocation.getArgument(0))).when(asyncRuntime).register(any());
        //noinspection SuspiciousMethodCalls
        doAnswer(invocation -> recurring.remove(invocation.getArgument(0))).when(asyncRuntime).deregister(any());
        when(asyncRuntime.isRunning()).thenReturn(true);
        when(fileMapper.mappingLimit()).thenReturn(mappingLimit);
        //NOTE: the file's file system decides whether whole regions are retouched, the file itself is never opened
        when(fileMapper.file()).thenReturn(new File(System.getProperty("java.io.tmpdir"), "async-region.mmap"));
        when(fileMapper.map(anyLong(), anyLong(), any(MappingMode.class)))
                .thenAnswer(invocation -> address(invocation.getArgument(0)));
        regionMapper = new AsyncRegionMapper(asyncRuntime,
                new SyncRegionMapper(fileMapper, new RegionMetricsImpl(REGION_SIZE, overlap,
                        (long) REGIONS * REGION_SIZE, false)),
                self -> new RingCacheRegionMapper(self, 4, true), mapAhead, mapAheadCacheSize,
                touchAheadMode, MappingConfigurations.defaultMappingCloseTimeoutNanos(),
                MappingConfigurations.defaultLifecycleListener(), CoreConfigurations.defaultErrorListener());
        assertEquals(1, recurring.size());
        return regionMapper;
    }

    private long address(final long position) {
        if (position + REGION_SIZE > (REGIONS + 1L) * REGION_SIZE) {
            throw new IllegalArgumentException("Attempt to map region at " + position + " exceeds max file size");
        }
        return data.address() + position;
    }

    /** Executes the async mapper until idle, returning the number of executions that performed work */
    private int executeAsyncMapper() {
        int work = 0;
        for (int i = 0; i < 100 && recurring.get(0).execute() > 0; i++) {
            work++;
        }
        return work;
    }

    @AfterEach
    void close() throws InterruptedException {
        if (regionMapper != null) {
            RecurringTasks.closeWhileExecuting(regionMapper::close, recurring.get(0));
        }
    }

    @Test
    void mapAheadStopsAtMappingLimit() {
        final RegionMapper mapper = regionMapper((long) REGIONS * REGION_SIZE, 2, 0);
        for (int region = 0; region < REGIONS; region++) {
            assertEquals(address((long) region * REGION_SIZE), mapper.map((long) region * REGION_SIZE, MAP_OR_CREATE));
            executeAsyncMapper();
        }
        verify(fileMapper, never()).map(longThat(position -> position >= (long) REGIONS * REGION_SIZE), anyLong(),
                any(MappingMode.class));
    }

    @ParameterizedTest(name = "overlap={0}")
    @ValueSource(booleans = {true, false})
    void mapAheadStopsAtMappingLimitWithLastRegionEndingThere(final boolean overlap) {
        final long lastRegion = (REGIONS - 1L) * REGION_SIZE;
        final RegionMapper mapper = regionMapper((long) REGIONS * REGION_SIZE, 2, 0, overlap, TouchAheadMode.REGION);
        for (long position = 0; position < lastRegion; position += REGION_SIZE) {
            assertEquals(address(position), mapper.map(position, MAP_OR_CREATE));
            executeAsyncMapper();
        }
        verify(fileMapper, never()).map(longThat(position -> position > lastRegion), anyLong(), any(MappingMode.class));
        verify(fileMapper, times(1)).map(lastRegion, REGION_SIZE, MAP_OR_CREATE);
        if (overlap) {
            verify(fileMapper, times(1)).map(lastRegion - REGION_SIZE, 2L * REGION_SIZE, MAP_OR_CREATE);
        }
    }

    @Test
    void requesterMapsSynchronouslyUntilMappedAhead() {
        final RegionMapper mapper = regionMapper((long) REGIONS * REGION_SIZE, 2, 0);
        assertEquals(address(0), mapper.map(0, MAP_OR_CREATE));
        verify(fileMapper).map(0L, REGION_SIZE, MAP_OR_CREATE);
        //map-ahead requested but not executed yet: the requester maps synchronously
        assertEquals(address(REGION_SIZE), mapper.map(REGION_SIZE, MAP_OR_CREATE));
        verify(fileMapper).map(REGION_SIZE, REGION_SIZE, MAP_OR_CREATE);
        executeAsyncMapper();
        verify(fileMapper).map(2L * REGION_SIZE, REGION_SIZE, MAP_OR_CREATE);
        assertEquals(address(2L * REGION_SIZE), mapper.map(2L * REGION_SIZE, MAP_OR_CREATE));
        verify(fileMapper).map(2L * REGION_SIZE, REGION_SIZE, MAP_OR_CREATE);
    }

    @ParameterizedTest(name = "touchAhead={0}")
    @ValueSource(strings = {"ADAPTIVE", "REGION"})
    void mapsAndTouchesAheadBackward(final TouchAheadMode touchAheadMode) {
        final long last = (REGIONS - 1L) * REGION_SIZE;
        final RegionMapper mapper = regionMapper((long) REGIONS * REGION_SIZE, 2, 0, false, touchAheadMode);
        assertEquals(address(last), mapper.map(last, MAP_OR_CREATE));
        executeAsyncMapper();
        verify(fileMapper).map(last - REGION_SIZE, REGION_SIZE, MAP_OR_CREATE);
        verify(fileMapper).map(last - 2L * REGION_SIZE, REGION_SIZE, MAP_OR_CREATE);
        //the regions below are taken from the slots, not mapped again
        assertEquals(address(last - REGION_SIZE), mapper.map(last - REGION_SIZE, MAP_OR_CREATE));
        assertEquals(address(last - 2L * REGION_SIZE), mapper.map(last - 2L * REGION_SIZE, MAP_OR_CREATE));
        verify(fileMapper, times(1)).map(last - REGION_SIZE, REGION_SIZE, MAP_OR_CREATE);
        verify(fileMapper, times(1)).map(last - 2L * REGION_SIZE, REGION_SIZE, MAP_OR_CREATE);
        assertTrue(regionMapper.toString().contains("|touchAhead=" + touchAheadMode), regionMapper.toString());
    }

    @Test
    void mapsAheadWithoutTouchingAhead() {
        final RegionMapper mapper = regionMapper((long) REGIONS * REGION_SIZE, 2, 0, false, TouchAheadMode.OFF);
        assertEquals(address(0), mapper.map(0, MAP_OR_CREATE));
        executeAsyncMapper();
        verify(fileMapper).map(REGION_SIZE, REGION_SIZE, MAP_OR_CREATE);
        assertTrue(regionMapper.toString().contains("|touchAhead=OFF"), regionMapper.toString());
    }

    @Test
    void failedMapAheadHandsSlotBackToRequester() {
        //single map-ahead slot shared by all positions
        final RegionMapper mapper = regionMapper(Long.MAX_VALUE, 1, 1);
        final long failing = REGION_SIZE;
        when(fileMapper.map(eq(failing), eq((long) REGION_SIZE), any(MappingMode.class)))
                .thenThrow(new IllegalStateException("mapping failed"))
                .thenAnswer(invocation -> address(failing));

        assertEquals(address(0), mapper.map(0, MAP_OR_CREATE));
        assertEquals(1, executeAsyncMapper(), "failed map-ahead executed once, not retried");
        verify(fileMapper, times(1)).map(eq(failing), eq((long) REGION_SIZE), any(MappingMode.class));

        //failed map-ahead is retried synchronously, which requests the next region ahead in the same slot
        assertEquals(address(failing), mapper.map(failing, MAP_OR_CREATE));
        verify(fileMapper, times(2)).map(eq(failing), eq((long) REGION_SIZE), any(MappingMode.class));
        assertEquals(1, executeAsyncMapper(), "slot handed back and next region mapped ahead");
        verify(fileMapper, times(1)).map(eq(2L * REGION_SIZE), eq((long) REGION_SIZE), any(MappingMode.class));
        assertNotEquals(NULL_ADDRESS, mapper.map(2L * REGION_SIZE, MAP_OR_CREATE));
        verify(fileMapper, times(1)).map(eq(2L * REGION_SIZE), eq((long) REGION_SIZE), any(MappingMode.class));
    }

    @Test
    void mapIfExistsDoesNotMapAhead() {
        final RegionMapper mapper = regionMapper((long) REGIONS * REGION_SIZE, 2, 0);
        assertEquals(address(0), mapper.map(0, MAP_IF_EXISTS));
        verify(fileMapper).map(0L, REGION_SIZE, MAP_IF_EXISTS);
        assertEquals(0, executeAsyncMapper(), "nothing to map ahead");
        verify(fileMapper, never()).map(anyLong(), anyLong(), eq(MAP_OR_CREATE));
    }
}
