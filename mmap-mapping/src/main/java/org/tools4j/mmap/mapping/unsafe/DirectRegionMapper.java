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

import org.tools4j.mmap.core.unsafe.Unsafe;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.RegionMetrics;

import static org.tools4j.mmap.mapping.api.NullValues.NULL_ADDRESS;

/**
 * A region mapper with direct access to a {@link FileMapper} to perform the mapping and unmapping operations.
 */
@Unsafe
interface DirectRegionMapper extends RegionMapper {
    @Override
    default AccessMode accessMode() {
        return fileMapper().accessMode();
    }

    FileMapper fileMapper();

    @Override
    default void sync(final long regionPosition, final long regionAddress, final int offset, final int length) {
        assert offset >= 0 && length >= 0 && offset + length <= regionMetrics().mappingSize(regionPosition);
        fileMapper().sync(regionPosition, regionAddress, offset, length);
    }

    @Override
    default long syncRegion(final long position, final int offset, final int length) {
        final FileMapper fileMapper = fileMapper();
        final RegionMetrics metrics = regionMetrics();
        final long mappingSize = metrics.mappingSize(position);
        final long address = fileMapper.map(position, mappingSize, MappingMode.MAP_IF_EXISTS);
        if (address <= NULL_ADDRESS) {
            return fileMapper.nextFilePosition(position);
        }
        try {
            fileMapper.sync(position, address, offset, length);
        } finally {
            fileMapper.unmap(position, address, mappingSize);
        }
        return position + metrics.regionSize();
    }

    @Override
    default boolean isMappedInCache(final long position) {
        return false;
    }
}
