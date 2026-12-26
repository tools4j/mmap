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

import org.tools4j.mmap.core.unsafe.Unsafe;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.RegionMetrics;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_ADDRESS;

/**
 * A direct region mapper that synchronously delegates mapping and unmapping requests to the underlying
 * {@link FileMapper}.
 */
@Unsafe
record SyncRegionMapper(FileMapper fileMapper, RegionMetrics regionMetrics) implements DirectRegionMapper {

    public SyncRegionMapper(final FileMapper fileMapper, final RegionMetrics regionMetrics) {
        this.fileMapper = requireNonNull(fileMapper);
        this.regionMetrics = requireNonNull(regionMetrics);
    }

    @Override
    public AccessMode accessMode() {
        return DirectRegionMapper.super.accessMode();
    }

    @Override
    public void sync(final long regionPosition, final long regionAddress, final int offset, final int length) {
        DirectRegionMapper.super.sync(regionPosition, regionAddress, offset, length);
    }

    @Override
    public long syncRegion(final long position, final int offset, final int length) {
        return DirectRegionMapper.super.syncRegion(position, offset, length);
    }

    @Override
    public TouchAheadCursor touchAheadCursor() {
        return DirectRegionMapper.super.touchAheadCursor();
    }

    @Override
    public boolean isMappedInCache(final long position) {
        return DirectRegionMapper.super.isMappedInCache(position);
    }


    @Override
    public long map(final long position, final MappingMode mode) {
        return DirectRegionMapper.super.map(position, mode);
    }

    @Override
    public void unmap(final long position, final long address) {
        DirectRegionMapper.super.unmap(position, address);
    }

    @Override
    public long mapInternal(final long position, final int mappingSize, final MappingMode mode) {
        final long addr = fileMapper.map(position, mappingSize, mode);
        return addr > 0 ? addr : NULL_ADDRESS;
    }

    @Override
    public void unmapInternal(final long position, final long address, final int mappingSize) {
        fileMapper.unmap(position, address, mappingSize);
    }

    @Override
    public boolean isClosed() {
        return fileMapper.isClosed();
    }

    @Override
    public void close() {
        if (!isClosed()) {
            fileMapper.close();
        }
    }

    @Override
    public String toString() {
        return "SyncRegionMapper" +
                ":fileMapper=" + fileMapper +
                "|regionMetrics=" + regionMetrics +
                "|closed=" + isClosed();
    }
}
