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
import org.tools4j.mmap.mapping.impl.LongLongMap;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_ADDRESS;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_POSITION;

/**
 * Region mapper with an unbounded cache and reference counting for mapped regions.  A region is unmapped when the count
 * reaches zero.  Actual mapping and unmapping operations are delegated to an underlying region mapper.
 */
@Unsafe
final class RefCountRegionMapper implements RegionMapper {

    private final RegionMapper baseMapper;
    private final LongLongMap positionToAddress;
    private final LongLongMap positionToRefCount;

    public RefCountRegionMapper(final RegionMapper baseMapper, final int initialCacheSize) {
        this.baseMapper = requireNonNull(baseMapper);
        this.positionToAddress = new LongLongMap(initialCacheSize, NULL_ADDRESS);
        this.positionToRefCount = new LongLongMap(initialCacheSize, 0);
    }

    @Override
    public AccessMode accessMode() {
        return baseMapper.accessMode();
    }

    @Override
    public RegionMetrics regionMetrics() {
        return baseMapper.regionMetrics();
    }


    @Override
    public long map(final long position, final MappingMode mode) {
        return RegionMapper.super.map(position, mode);
    }

    @Override
    public void unmap(final long position, final long address) {
        RegionMapper.super.unmap(position, address);
    }

    @Override
    public long mapInternal(final long position, final int mappingSize, final MappingMode mode) {
        long addr = positionToAddress.get(position);
        if (addr != NULL_ADDRESS) {
            positionToRefCount.put(position, positionToRefCount.get(position) + 1);
            return addr;
        }
        addr = baseMapper.mapInternal(position, mappingSize, mode);
        if (addr != NULL_ADDRESS) {
            positionToAddress.put(position, addr);
            positionToRefCount.put(position, 1);
            return addr;
        }
        return NULL_ADDRESS;
    }

    private boolean isInLocalCache(final long position) {
        return positionToAddress.containsKey(position);
    }

    @Override
    public void sync(final long regionPosition, final long regionAddress, final int offset, final int length) {
        baseMapper.sync(regionPosition, regionAddress, offset, length);
    }

    @Override
    public long syncRegion(final long position, final int offset, final int length) {
        final long address = positionToAddress.get(position);
        if (address != NULL_ADDRESS) {
            baseMapper.sync(position, address, offset, length);
            return position + regionMetrics().regionSize();
        }
        return baseMapper.syncRegion(position, offset, length);
    }

    @Override
    public TouchAheadState touchAheadState() {
        //NOTE: a touch-ahead state serves one mapping, while a pool shares this mapper among many
        return null;
    }

    @Override
    public boolean isMappedInCache(final long position) {
        return isInLocalCache(position) || baseMapper.isMappedInCache(position);
    }

    @Override
    public void unmapInternal(final long position, final long address, final int mappingSize) {
        final long addr = positionToAddress.get(position);
        if (addr != address) {
            throw new IllegalArgumentException("Position " + position + " is mapped to " + addr +
                    " but provided address is " + address);
        }
        final long remaining = positionToRefCount.get(position) - 1;
        if (remaining > 0) {
            positionToRefCount.put(position, remaining);
        } else {
            assert remaining == 0 : "remaining is negative";
            positionToRefCount.remove(position);
            positionToAddress.remove(position);
            baseMapper.unmapInternal(position, address, mappingSize);
        }
    }

    @Override
    public boolean isClosed() {
        return baseMapper.isClosed();
    }

    @Override
    public void close() {
        if (!isClosed()) {
            try {
                if (!positionToAddress.isEmpty()) {
                    final int mappingSize = regionMetrics().mappingSize();
                    //NOTE: some garbage here
                    positionToAddress.forEach((pos, addr) -> {
                        if (pos != NULL_POSITION) {
                            baseMapper.unmapInternal(pos, addr, mappingSize);
                        }
                    });
                }
            } finally {
                positionToAddress.clear();
                positionToRefCount.clear();
                baseMapper.close();
            }
        }
    }

    @Override
    public String toString() {
        return "RefCountRegionMapper" +
                ":cached=" + positionToAddress.size() +
                "|baseMapper=" + baseMapper;
    }
}
