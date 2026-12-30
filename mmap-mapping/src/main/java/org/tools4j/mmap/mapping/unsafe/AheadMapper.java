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

import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;
import org.tools4j.mmap.core.unsafe.Unsafe;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.RegionMetrics;

import java.util.function.Function;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.core.internal.CacheLines.CACHE_LINE_LENGTH;
import static org.tools4j.mmap.core.internal.CacheLines.PADDING_LENGTH;
import static org.tools4j.mmap.core.internal.PowersOfTwo.ceilingPowerOfTwo;
import static org.tools4j.mmap.core.internal.Validations.validateGreaterThanZero;
import static org.tools4j.mmap.core.internal.Validations.validatePowerOfTwo;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_ADDRESS;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_POSITION;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateAheadMappingCacheSize;

/**
 * Maps regions ahead of the requester: the base of the cache chain of an {@link AsyncRegionMapper}. The requester
 * takes a region from the {@linkplain MappingSlots slots} if it was mapped ahead, else maps it synchronously, and
 * requests the next regions once it accesses regions sequentially, forward or backward, but not for random-access
 * patterns; the runtime thread {@linkplain #mapRequested(FileMapper, MappedCallback) maps} the requested regions.
 * <p>
 * Requester and runtime thread each have their side of the methods; the requester's are single-threaded like the
 * region mapper chain, the runtime thread's run on that thread only.
 */
@Unsafe
final class AheadMapper implements RegionMapper {
    private final DirectRegionMapper baseMapper;
    private final MappingSlots slots;
    private final int mapAhead;
    /** Last region position that may be mapped ahead without exceeding the file mapper's mapping limit */
    private final long maxAheadPosition;
    private final RegionMapper cachingMapper;
    private long lastPositionMapped = NULL_POSITION;
    /** Orders the requests, here rather than in the slots, whose fields the runtime thread reads all the time */
    private long requestSequence;
    private long asyncStats;
    private long syncStats;
    private long busyStats;

    /**
     * Constructor.
     *
     * @param baseMapper        the mapper of the regions not mapped ahead, and of the file mapper to map ahead through
     * @param cacheFactory      creates the cache chain on top of this mapper
     * @param mapAhead          the number of regions to map ahead
     * @param mapAheadCacheSize the number of slots, at least the number of regions to map ahead, or 0 or less for the
     *                          next power of two of it
     */
    AheadMapper(final DirectRegionMapper baseMapper,
                final Function<? super RegionMapper, ? extends RegionMapper> cacheFactory,
                final int mapAhead,
                final int mapAheadCacheSize) {
        validateGreaterThanZero("Map ahead", mapAhead);
        this.baseMapper = requireNonNull(baseMapper);
        this.slots = new MappingSlots(slotCount(mapAhead, mapAheadCacheSize), baseMapper.regionMetrics());
        this.mapAhead = mapAhead;
        //NOTE: the last region of a file with a mapping limit is mapped up to the limit, without overlap
        this.maxAheadPosition = baseMapper.fileMapper().mappingLimit() - baseMapper.regionMetrics().regionSize();
        //NOTE: last, as the cache factory gets this mapper
        this.cachingMapper = cacheFactory.apply(this);
    }

    private static int slotCount(final int mapAhead, final int mapAheadCacheSize) {
        if (mapAheadCacheSize <= 0) {
            return ceilingPowerOfTwo(mapAhead);
        }
        validateAheadMappingCacheSize(mapAheadCacheSize);
        if (mapAhead > mapAheadCacheSize) {
            throw new IllegalArgumentException("Map-ahead cache size cannot be less than map-ahead value " +
                    mapAhead + ": " + mapAheadCacheSize);
        }
        return mapAheadCacheSize;
    }

    /** The cache chain on top of this mapper, created by the cache factory */
    RegionMapper cachingMapper() {
        return cachingMapper;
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
    public long mapInternal(final long position, final MappingMode mode) {
        long addr = slots.consumeAddressIfMapped(position);
        if (addr >= NULL_ADDRESS) {
            asyncStats++;
        }
        if (addr <= NULL_ADDRESS) {
            syncStats++;
            addr = baseMapper.mapInternal(position, mode);
            if (addr == NULL_ADDRESS) {
                return NULL_ADDRESS;
            }
        }
        //NOTE: a region mapped only if it exists is no sequential access, and mapping ahead from it would extend
        //      the file beyond what exists
        if (mode != MappingMode.MAP_IF_EXISTS) {
            requestAhead(position);
        }
        return addr;
    }

    private void requestAhead(final long position) {
        assert position >= 0;
        final int regionSize = regionMetrics().regionSize();
        final long lastPosMapped = lastPositionMapped;
        if (position != lastPosMapped) {
            lastPositionMapped = position;
            long increment;
            if (position == lastPosMapped + regionSize || (position == 0 && lastPosMapped == NULL_POSITION)) {
                //sequential forward access
                increment = regionSize;
            } else if (position == lastPosMapped - regionSize || (position > 0 && lastPosMapped == NULL_POSITION)) {
                //sequential backward access
                increment = -regionSize;
            } else {
                //else: random access pattern, we don't try to predict the next access
                return;
            }
            long nextPosition = position;
            for (int i = 0; i < mapAhead && (nextPosition += increment) >= 0 && nextPosition <= maxAheadPosition; i++) {
                if (!cachingMapper.isMappedInCache(nextPosition) && !slots.request(nextPosition, ++requestSequence)) {
                    busyStats++;
                }
            }
        }
    }

    /**
     * Maps the region requested first, if any, on the runtime thread, unmapping the one the requester left in its
     * slot, and hands the slot back to the requester; a failing map hands it back unmapped.
     *
     * @param fileMapper the file mapper for the runtime thread
     * @param callback   gets the position and address of each region mapped ahead, before the requester can use it
     * @return 1 if a slot was handed back, else 0
     */
    int mapRequested(final FileMapper fileMapper, final MappedCallback callback) {
        final int index = slots.nextRequested();
        if (index < 0) {
            return 0;
        }
        final RegionMetrics metrics = regionMetrics();
        final long requested = slots.requestedPosition(index);
        final long mapped = slots.mappedPosition(index);
        if (mapped != requested) {
            final long addr = slots.mappedAddress(index);
            if (addr != NULL_ADDRESS) {
                assert mapped != NULL_POSITION;
                fileMapper.unmap(mapped, addr, metrics.mappingSize(mapped));
                slots.mapped(index, NULL_POSITION, NULL_ADDRESS);
            } else {
                assert mapped == NULL_POSITION;
            }
            if (requested != NULL_POSITION) {
                long mappedAddr;
                try {
                    mappedAddr = fileMapper.map(requested, metrics.mappingSize(requested), MappingMode.MAP_OR_CREATE);
                    if (mappedAddr > NULL_ADDRESS) {
                        callback.onMapped(requested, mappedAddr);
                    }
                } catch (final RuntimeException e) {
                    //NOTE: mapping ahead is speculative, the requester maps synchronously when needed and gets
                    //      the error then; the slot must be handed back to the requester in any case
                    mappedAddr = NULL_ADDRESS;
                }
                slots.mapped(index, requested, Math.max(mappedAddr, NULL_ADDRESS));
            }
        }
        slots.handBack(index);
        return 1;
    }

    @Override
    public void unmapInternal(final long position, final long address) {
        baseMapper.unmapInternal(position, address);
    }

    @Override
    public void sync(final long regionPosition, final long regionAddress, final int offset, final int length) {
        baseMapper.sync(regionPosition, regionAddress, offset, length);
    }

    @Override
    public long syncRegion(final long position, final int offset, final int length) {
        //NOTE: regions mapped ahead hold no writes yet
        return baseMapper.syncRegion(position, offset, length);
    }

    @Override
    public boolean isMappedInCache(final long position) {
        return false;
    }

    @Override
    public TouchAheadState touchAheadState() {
        return null;
    }

    @Override
    public boolean isClosed() {
        return baseMapper.isClosed();
    }

    /** Unmaps the regions mapped ahead and closes the base mapper, once the runtime thread maps nothing any more */
    @Override
    public void close() {
        if (!isClosed()) {
            slots.unmapAll(baseMapper.fileMapper());
            baseMapper.close();
        }
    }

    StringBuilder describeStatisticsTo(final StringBuilder sb) {
        return sb.append("(async=").append(asyncStats)
                .append("|sync=").append(syncStats)
                .append("|busy=").append(busyStats)
                .append(')');
    }

    @Override
    public String toString() {
        return "AheadMapper:baseMapper=" + baseMapper;
    }

    /** Gets each region mapped ahead on the runtime thread, before the requester can use it */
    @FunctionalInterface
    interface MappedCallback {
        /** A callback doing nothing */
        MappedCallback NO_OP = (position, address) -> {};

        /**
         * Called with a region mapped ahead.
         *
         * @param position the region's position
         * @param address  the address of its mapping
         */
        void onMapped(long position, long address);
    }

    /**
     * The slots handed between the requester and the runtime thread, one entry of 256 bytes per slot, aligned to 128:
     * the ownership flag on the entry's second cache line, the slot's record (requested sequence and position, mapped
     * position and address) on its third, so that no two entries share a cache line or a 128-byte pair, and the
     * runtime thread spinning on the flags never reads a line with a record. The record is accessed with plain reads
     * and writes by the slot's owner, piggybacking on the release and acquire of the flag handing the slot over.
     */
    static final class MappingSlots {
        /** Returned by {@link #consumeAddressIfMapped(long)} if the region is not mapped ahead */
        static final long ADDRESS_UNAVAILABLE = NULL_ADDRESS - 1;
        private static final long NULL_SEQUENCE = 0;
        private static final int ENTRY_LENGTH = 4 * CACHE_LINE_LENGTH;
        private static final int OWNERSHIP_OFFSET = CACHE_LINE_LENGTH;
        private static final int RECORD_OFFSET = 2 * CACHE_LINE_LENGTH;
        private static final int OWNED_BY_REQUESTER = 0;
        private static final int OWNED_BY_MAPPER = 1;
        private static final int REQ_SEQUENCE_OFFSET = 0;
        private static final int REQ_POSITION_OFFSET = 1;
        private static final int MAP_POSITION_OFFSET = 2;
        private static final int MAP_ADDRESS_OFFSET = 3;
        private final MutableMemoryBuffer entries;
        private final int slots;
        private final int indexMask;
        private final RegionMetrics regionMetrics;
        private final int regionSizeShift;

        MappingSlots(final int slots, final RegionMetrics regionMetrics) {
            final int regionSize = regionMetrics.regionSize();
            validatePowerOfTwo("Ahead cache size", slots);
            validatePowerOfTwo("Region size", regionSize);
            this.entries = MemoryBuffers.allocateDirect(slots * ENTRY_LENGTH, PADDING_LENGTH);
            this.slots = slots;
            this.indexMask = slots - 1;
            this.regionMetrics = regionMetrics;
            this.regionSizeShift = Integer.SIZE - Integer.numberOfLeadingZeros(regionSize - 1);
            for (int i = 0; i < slots; i++) {
                put(i, REQ_SEQUENCE_OFFSET, NULL_SEQUENCE);
                put(i, REQ_POSITION_OFFSET, NULL_POSITION);
                put(i, MAP_POSITION_OFFSET, NULL_POSITION);
                put(i, MAP_ADDRESS_OFFSET, NULL_ADDRESS);
            }
        }

        private static int ownershipOffset(final int index) {
            return ENTRY_LENGTH * index + OWNERSHIP_OFFSET;
        }

        private static int recordOffset(final int index, final int field) {
            return ENTRY_LENGTH * index + RECORD_OFFSET + field * Long.BYTES;
        }

        private long get(final int index, final int field) {
            return entries.getLong(recordOffset(index, field));
        }

        private void put(final int index, final int field, final long value) {
            entries.putLong(recordOffset(index, field), value);
        }

        private int indexForPosition(final long position) {
            return (int) (indexMask & (position >>> regionSizeShift));
        }

        private boolean isOwnedByMapper(final int index) {
            return entries.getIntAcquire(ownershipOffset(index)) == OWNED_BY_MAPPER;
        }

        private boolean isOwnedByRequester(final int index) {
            if (get(index, REQ_SEQUENCE_OFFSET) == NULL_SEQUENCE) {
                return true;
            }
            if (isOwnedByMapper(index)) {
                return false;
            }
            put(index, REQ_SEQUENCE_OFFSET, NULL_SEQUENCE);
            put(index, REQ_POSITION_OFFSET, NULL_POSITION);
            return true;
        }

        private boolean isMapped(final int index, final long position) {
            return get(index, MAP_POSITION_OFFSET) == position && isOwnedByRequester(index) &&
                    get(index, MAP_POSITION_OFFSET) == position;
        }

        //NOTE: requester side

        /**
         * Takes the address of the region if mapped ahead.
         *
         * @return the address, {@code NULL_ADDRESS} if mapping it ahead failed, or {@link #ADDRESS_UNAVAILABLE} if not
         *         mapped ahead
         */
        long consumeAddressIfMapped(final long position) {
            final int index = indexForPosition(position);
            if (isMapped(index, position)) {
                final long addr = get(index, MAP_ADDRESS_OFFSET);
                put(index, MAP_POSITION_OFFSET, NULL_POSITION);
                put(index, MAP_ADDRESS_OFFSET, NULL_ADDRESS);
                return addr;
            }
            return ADDRESS_UNAVAILABLE;
        }

        /**
         * Requests mapping the position as the given request, unless requested or mapped already.
         *
         * @return false if the slot is busy with another request, else true
         */
        boolean request(final long position, final long sequence) {
            final int index = indexForPosition(position);
            if (get(index, REQ_POSITION_OFFSET) == position) {
                return true;
            }
            if (isOwnedByMapper(index)) {
                return false;
            }
            if (get(index, MAP_POSITION_OFFSET) == position) {
                if (get(index, MAP_ADDRESS_OFFSET) != NULL_ADDRESS) {
                    //already mapped
                    return true;
                }
                //map attempted but NULL_ADDRESS returned, try again
                put(index, MAP_POSITION_OFFSET, NULL_POSITION);
            }
            put(index, REQ_POSITION_OFFSET, position);
            put(index, REQ_SEQUENCE_OFFSET, sequence);
            entries.putIntRelease(ownershipOffset(index), OWNED_BY_MAPPER);
            return true;
        }

        //NOTE: runtime thread side

        /** Returns the index of the slot requested first, or -1 if none is requested */
        int nextRequested() {
            long minSequence = Long.MAX_VALUE;
            int index = -1;
            for (int i = 0; i < slots; i++) {
                long seq;
                if (isOwnedByMapper(i) && (seq = get(i, REQ_SEQUENCE_OFFSET)) < minSequence) {
                    minSequence = seq;
                    index = i;
                }
            }
            return index;
        }

        long requestedPosition(final int index) {
            return get(index, REQ_POSITION_OFFSET);
        }

        long mappedPosition(final int index) {
            return get(index, MAP_POSITION_OFFSET);
        }

        long mappedAddress(final int index) {
            return get(index, MAP_ADDRESS_OFFSET);
        }

        /** Records the region mapped in the slot, {@code NULL_POSITION} and {@code NULL_ADDRESS} for none */
        void mapped(final int index, final long position, final long address) {
            put(index, MAP_ADDRESS_OFFSET, address);
            put(index, MAP_POSITION_OFFSET, position);
        }

        /** Hands the slot back to the requester, publishing what was recorded */
        void handBack(final int index) {
            entries.putIntRelease(ownershipOffset(index), OWNED_BY_REQUESTER);
        }

        //NOTE: closing side

        /** Unmaps the regions mapped ahead, once the runtime thread maps nothing any more */
        void unmapAll(final FileMapper fileMapper) {
            for (int i = 0; i < slots; i++) {
                final long pos = get(i, MAP_POSITION_OFFSET);
                final long addr = get(i, MAP_ADDRESS_OFFSET);
                put(i, REQ_SEQUENCE_OFFSET, NULL_SEQUENCE);
                put(i, REQ_POSITION_OFFSET, NULL_POSITION);
                put(i, MAP_POSITION_OFFSET, NULL_POSITION);
                put(i, MAP_ADDRESS_OFFSET, NULL_ADDRESS);
                if (pos != NULL_POSITION && addr != NULL_ADDRESS) {
                    fileMapper.unmap(pos, addr, regionMetrics.mappingSize(pos));
                }
            }
        }
    }
}
