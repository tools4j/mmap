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

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.tools4j.mmap.mapping.unsafe.MappingMode.MAP_OR_CREATE;
import static org.tools4j.mmap.mapping.unsafe.RecordingRegionMapper.address;
import static org.tools4j.mmap.mapping.unsafe.RecordingRegionMapper.position;

/**
 * Unit test for {@link RingCacheRegionMapper}, verified through the calls reaching the base mapper.
 */
class RingCacheRegionMapperTest {

    private final RecordingRegionMapper base = new RecordingRegionMapper(64);

    @ParameterizedTest(name = "deferUnmapping={0}")
    @ValueSource(booleans = {false, true})
    void syncRegionUsesCachedMappingAndPassesUncachedRegionsOn(final boolean deferUnmapping) {
        final RegionMapper mapper = new RingCacheRegionMapper(base, 4, deferUnmapping);
        mapper.map(position(1), MAP_OR_CREATE);
        mapper.map(position(2), MAP_OR_CREATE);
        mapper.unmap(position(2), address(position(2)));
        base.takeCalls();
        assertTrue(mapper.syncRegion(position(1), 8, 16));
        mapper.syncRegion(position(2), 8, 16);
        //same slot as region 1
        mapper.syncRegion(position(5), 8, 16);
        assertEquals(List.of("sync:1@8+16", deferUnmapping ? "sync:2@8+16" : "syncRegion:2@8+16",
                "syncRegion:5@8+16"), base.takeCalls());
        assertEquals(deferUnmapping ? 2 : 1, base.mapped(), "nothing mapped or unmapped");
    }
}
