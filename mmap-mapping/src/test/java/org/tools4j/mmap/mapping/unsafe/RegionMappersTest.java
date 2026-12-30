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
import org.tools4j.mmap.core.base.LifecycleListener;
import org.tools4j.mmap.core.idle.Idler;
import org.tools4j.mmap.mapping.api.AsyncRuntime;
import org.tools4j.mmap.mapping.api.RegionMetrics;
import org.tools4j.mmap.mapping.config.MappingConfigurations;
import org.tools4j.mmap.mapping.config.TouchAheadMode;
import org.tools4j.mmap.mapping.impl.RegionMetricsImpl;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * Unit test for the cache decorator chain assembled by {@link RegionMappers}.
 */
class RegionMappersTest {

    private static final int REGION_SIZE = MappingConfigurations.REGION_SIZE_DEFAULT;
    private static final RegionMetrics REGION_METRICS = new RegionMetricsImpl(REGION_SIZE, false, REGION_SIZE, false);

    @Test
    void syncRegionMapperWithRingAndLruCacheUsesRingCacheSizeForRingCache() {
        final FileMapper fileMapper = mock(FileMapper.class);
        final int regionSize = MappingConfigurations.REGION_SIZE_DEFAULT;
        //LRU cache size deliberately not a power of two, which a ring cache would reject
        final RegionMapper mapper = RegionMappers.createSyncRegionMapper(fileMapper,
                new RegionMetricsImpl(regionSize, false, regionSize, false), 4, 3, false);
        final String description = mapper.toString();
        assertTrue(description.startsWith("RingCacheRegionMapper:cacheSize=4|"), description);
        assertTrue(description.contains("baseMapper=LruCacheRegionMapper"), description);
    }

    @Test
    void syncRegionMapperWithCacheSizeHasRingCache() {
        final RegionMapper mapper = RegionMappers.createSyncRegionMapper(mock(FileMapper.class), REGION_METRICS, 4);
        final String description = mapper.toString();
        assertTrue(description.startsWith("RingCacheRegionMapper:cacheSize=4|"), description);
        assertTrue(description.contains("baseMapper=SyncRegionMapper"), description);
    }

    @Test
    void syncRegionMapperWithUnmappingRuntimeUnmapsAsync() {
        try (final AsyncRuntime unmappingRuntime = AsyncRuntime.create("unmapping", Idler.yielding(), false);
             final RegionMapper mapper = RegionMappers.createSyncRegionMapper(mock(FileMapper.class), REGION_METRICS,
                     4, 0, false, unmappingRuntime, 8)) {
            final String description = mapper.toString();
            assertTrue(description.startsWith("RingCacheRegionMapper:cacheSize=4|"), description);
            assertTrue(description.contains("baseMapper=SyncRegionMapperAsyncUnmapper"), description);
            assertTrue(description.contains("unmappingCacheSize=8"), description);
        }
    }

    @Test
    void asyncRegionMapperUsesGivenTouchAheadMode() {
        try (final AsyncRuntime mappingRuntime = AsyncRuntime.create("mapping", Idler.yielding(), false);
             final RegionMapper mapper = RegionMappers.createAsyncRegionMapper(mock(FileMapper.class),
                     REGION_METRICS, 4, 0, false, mappingRuntime, 2, 0, TouchAheadMode.OFF,
                     LifecycleListener.NO_OP)) {
            final String description = mapper.toString();
            assertTrue(description.startsWith("AsyncRegionMapper:"), description);
            assertTrue(description.contains("touchAhead=OFF"), description);
        }
    }
}
