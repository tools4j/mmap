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

import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.RegionMetrics;
import org.tools4j.mmap.mapping.impl.RegionMetricsImpl;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.tools4j.mmap.mapping.api.NullValues.NULL_ADDRESS;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_POSITION;
import static org.tools4j.mmap.mapping.impl.Constants.REGION_SIZE_GRANULARITY;

/**
 * Base region mapper for cache tests: records map and unmap calls and returns a synthetic address for every position
 * up to {@link #maxPosition()}, and {@code NULL_ADDRESS} beyond. Addresses are never dereferenced by the caching
 * mappers under test, so no actual memory is mapped.
 * <p>
 * The first live mapping of a position gets {@link #address(long)}; mapping a position again while still mapped
 * returns a different address, as a real mapper would.
 */
final class RecordingRegionMapper implements RegionMapper {

    static final int REGION_SIZE = (int) REGION_SIZE_GRANULARITY;
    private static final long ADDRESS_BASE = 1L << 40;
    private static final long GENERATION_STEP = 1L << 36;

    private final RegionMetrics regionMetrics = new RegionMetricsImpl(REGION_SIZE, 0);
    private final long maxPosition;
    private final List<String> calls = new ArrayList<>();
    //NOTE: concurrent, so that another thread can check whether an address is mapped
    private final Set<Long> liveAddresses = ConcurrentHashMap.newKeySet();
    private boolean closed;

    RecordingRegionMapper(final int regions) {
        this.maxPosition = (long) (regions - 1) * REGION_SIZE;
    }

    static long position(final int region) {
        return (long) region * REGION_SIZE;
    }

    static long address(final long position) {
        return ADDRESS_BASE + position;
    }

    long maxPosition() {
        return maxPosition;
    }

    /** @return calls since last invocation, e.g. ["map:2", "unmap:0"] with region indices */
    List<String> takeCalls() {
        final List<String> result = new ArrayList<>(calls);
        calls.clear();
        return result;
    }

    /** @return true if the address is mapped through this mapper, also called by other threads */
    boolean isMapped(final long address) {
        return liveAddresses.contains(address);
    }

    /** @return number of regions currently mapped through this mapper */
    int mapped() {
        return liveAddresses.size();
    }

    @Override
    public AccessMode accessMode() {
        return AccessMode.READ_WRITE;
    }

    @Override
    public RegionMetrics regionMetrics() {
        return regionMetrics;
    }

    @Override
    public long mapInternal(final long position, final int regionSize, final MappingMode mode) {
        if (position > maxPosition) {
            return NULL_ADDRESS;
        }
        calls.add("map:" + position / REGION_SIZE);
        long address = address(position);
        while (!liveAddresses.add(address)) {
            address += GENERATION_STEP;
        }
        return address;
    }

    @Override
    public void unmapInternal(final long position, final long address, final int regionSize) {
        if ((address - address(position)) % GENERATION_STEP != 0 || !liveAddresses.remove(address)) {
            throw new IllegalArgumentException("Position " + position + " is not mapped to address " + address);
        }
        calls.add("unmap:" + position / REGION_SIZE);
    }

    @Override
    public boolean isMappedInCache(final long position) {
        return false;
    }

    @Override
    public void sync(final long regionPosition, final long regionAddress, final int offset, final int length) {
        calls.add("sync:" + regionPosition / REGION_SIZE + "@" + (regionAddress - address(regionPosition) + offset) + "+" +
                length);
    }

    @Override
    public long syncRegion(final long position, final int offset, final int length) {
        calls.add("syncRegion:" + position / REGION_SIZE + "@" + offset + "+" + length);
        return position <= maxPosition ? position + REGION_SIZE : NULL_POSITION;
    }

    @Override
    public TouchAheadState touchAheadState() {
        return null;
    }

    @Override
    public boolean isClosed() {
        return closed;
    }

    @Override
    public void close() {
        calls.add("close");
        closed = true;
    }

    @Override
    public String toString() {
        return "RecordingRegionMapper:mapped=" + mapped() + "|closed=" + closed;
    }
}
