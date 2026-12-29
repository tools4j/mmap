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

import org.tools4j.mmap.core.base.Describable;
import org.tools4j.mmap.core.base.ErrorListener;
import org.tools4j.mmap.core.base.LifecycleListener;
import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;
import org.tools4j.mmap.core.config.CoreConfigurations;
import org.tools4j.mmap.core.unsafe.Unsafe;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.AsyncRuntime;
import org.tools4j.mmap.mapping.api.RegionMetrics;
import org.tools4j.mmap.mapping.config.MappingConfigurations;
import org.tools4j.mmap.mapping.config.TouchAheadMode;
import org.tools4j.mmap.mapping.impl.RecurringRunner;
import org.tools4j.mmap.mapping.impl.RecurringRunner.StoppableRecurring;

import java.io.File;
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
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateCloseTimeout;

/**
 * A region mapper that attempts to run ahead and pre-map regions that are likely going to be requested next.  Regions
 * are pre-mapped if sequential forward or backward requests are detected, but not for random-access patterns.
 * <p>
 * The actual mapping and unmapping operations are delegated to another underlying region mapper (usually either a
 * {@link SyncRegionMapper} or a {@link SyncRegionMapperAsyncUnmapper}).  A cache is used to store mapped positions
 */
@Unsafe
final class AsyncRunAheadRegionMapper implements RegionMapper, Describable {

    private static final long ADDRESS_UNAVAILABLE = NULL_ADDRESS - 1;

    private final RegionMapper baseMapper;
    private final RegionMapper cachingMapper;
    private final LifecycleListener lifecycleListener;
    private final SharedState sharedState;
    private final TouchAheadMode touchAheadMode;
    private final TouchAheadState touchAheadState;
    private final AsyncMapper asyncMapper;
    private final RecurringRunner asyncMapperRunner;
    private final int mapAhead;
    /** Last region position that may be mapped ahead without exceeding the file mapper's mapping limit */
    private final long maxAheadPosition;
    private long lastPositionMapped;
    /** Orders the requests, here rather than in the shared state, whose fields the mapping thread reads all the time */
    private long requestSequence;
    private long asyncStats;
    private long syncStats;
    private long busyStats;

    public AsyncRunAheadRegionMapper(final AsyncRuntime asyncRuntime,
                                     final DirectRegionMapper baseMapper,
                                     final int ringCacheSize,
                                     final boolean deferUnmap,
                                     final int mapAhead,
                                     final int mapAheadCacheSize) {
        this(asyncRuntime,
                baseMapper,
                self -> new RingCacheRegionMapper(self, ringCacheSize, deferUnmap),
                mapAhead, mapAheadCacheSize);
    }

    public AsyncRunAheadRegionMapper(final AsyncRuntime asyncRuntime,
                                     final DirectRegionMapper baseMapper,
                                     final Function<? super RegionMapper, ? extends RegionMapper> cacheFactory,
                                     final int mapAhead,
                                     final int mapAheadCacheSize) {
        this(asyncRuntime, baseMapper, cacheFactory, mapAhead, mapAheadCacheSize,
                MappingConfigurations.defaultLifecycleListener());
    }

    public AsyncRunAheadRegionMapper(final AsyncRuntime asyncRuntime,
                                     final DirectRegionMapper baseMapper,
                                     final Function<? super RegionMapper, ? extends RegionMapper> cacheFactory,
                                     final int mapAhead,
                                     final int mapAheadCacheSize,
                                     final LifecycleListener lifecycleListener) {
        this(asyncRuntime, baseMapper, cacheFactory, mapAhead, mapAheadCacheSize,
                MappingConfigurations.defaultTouchAheadMode(), MappingConfigurations.defaultMappingCloseTimeoutNanos(),
                lifecycleListener, CoreConfigurations.defaultErrorListener());
    }

    public AsyncRunAheadRegionMapper(final AsyncRuntime asyncRuntime,
                                     final DirectRegionMapper baseMapper,
                                     final Function<? super RegionMapper, ? extends RegionMapper> cacheFactory,
                                     final int mapAhead,
                                     final int mapAheadCacheSize,
                                     final TouchAheadMode touchAheadMode,
                                     final long closeTimeoutNanos,
                                     final LifecycleListener lifecycleListener,
                                     final ErrorListener errorListener) {
        requireNonNull(asyncRuntime);
        requireNonNull(baseMapper);
        requireNonNull(cacheFactory);
        validateGreaterThanZero("Map ahead", mapAhead);
        validateCloseTimeout(closeTimeoutNanos);
        final int cacheSize = mapAheadCacheSize(mapAhead, mapAheadCacheSize);
        this.baseMapper = requireNonNull(baseMapper);
        this.lifecycleListener = requireNonNull(lifecycleListener);
        this.maxAheadPosition = baseMapper.fileMapper().mappingLimit() - baseMapper.regionMetrics().mappingSize();
        this.cachingMapper = cacheFactory.apply(new AheadMapper());
        final RegionMetrics regionMetrics = baseMapper.regionMetrics();
        final File file = baseMapper.fileMapper().file();
        final TouchAheadMode resolvedTouchAheadMode = touchAheadMode.resolve(file);
        this.sharedState = new SharedState(cacheSize, regionMetrics, resolvedTouchAheadMode);
        final AheadToucher toucher = AheadToucher.create(resolvedTouchAheadMode, regionMetrics,
                baseMapper.accessMode() != AccessMode.READ_ONLY, this, file, errorListener);
        this.touchAheadMode = resolvedTouchAheadMode;
        this.touchAheadState = toucher == null ? null : toucher.state;
        this.asyncMapper = new AsyncMapper(FileMappers.forThread(baseMapper.fileMapper()), sharedState, toucher);
        this.mapAhead = mapAhead;
        this.lastPositionMapped = NULL_POSITION;
        //NOTE: the source of the errors while stopping, which only describes this mapper once it is constructed
        this.asyncMapperRunner = RecurringRunner.start(asyncRuntime, asyncMapper, closeTimeoutNanos, false, this,
                errorListener);
        lifecycleListener.onOpened(this);
    }

    private static int mapAheadCacheSize(final int mapAhead, final int mapAheadCacheSize) {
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
        return cachingMapper.mapInternal(position, mappingSize, mode);
    }

    @Override
    public void sync(final long regionPosition, final long regionAddress, final int offset, final int length) {
        baseMapper.sync(regionPosition, regionAddress, offset, length);
    }

    @Override
    public long syncRegion(final long position, final int offset, final int length) {
        return cachingMapper.syncRegion(position, offset, length);
    }

    @Override
    public boolean isMappedInCache(final long position) {
        return cachingMapper.isMappedInCache(position);
    }

    @Override
    public TouchAheadState touchAheadState() {
        return touchAheadState;
    }

    private void mapAhead(final long position) {
        assert position >= 0;
        final int mapAhead = this.mapAhead;
        if (mapAhead <= 0) {
            return;
        }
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
            //noinspection UnnecessaryLocalVariable
            final SharedState shared = sharedState;
            long nextPosition = position;
            for (int i = 0; i < mapAhead && (nextPosition += increment) >= 0 && nextPosition <= maxAheadPosition; i++) {
                if (!isMappedInCache(nextPosition) && !shared.requestMapping(nextPosition, ++requestSequence)) {
                    busyStats++;
                }
            }
        }
    }

    @Override
    public void unmapInternal(final long position, final long address, final int mappingSize) {
        cachingMapper.unmapInternal(position, address, mappingSize);
    }

    @Override
    public boolean isClosed() {
        return baseMapper.isClosed();
    }

    @Override
    public void close() {
        if (!isClosed()) {
            cachingMapper.close();
            baseMapper.close();
            lifecycleListener.onClosed(this);
        }
    }

    @Override
    public StringBuilder describeTo(final StringBuilder sb) {
        sb.append("AsyncRunAheadRegionMapper")
                .append(":mapAhead=").append(mapAhead)
                .append("|cachingMapper=").append(cachingMapper)
                .append("|statistics=(async=").append(asyncStats)
                .append("|sync=").append(syncStats)
                .append("|busy=").append(busyStats)
                .append(')');
        final AheadToucher toucher = asyncMapper.toucher();
        sb.append("|touchAhead=").append(touchAheadMode);
        return toucher == null ? sb : toucher.describeTo(sb);
    }

    @Override
    public String toString() {
        return Describable.describe(this);
    }

    private final class AheadMapper implements RegionMapper {
        @Override
        public AccessMode accessMode() {
            return AsyncRunAheadRegionMapper.this.accessMode();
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
            long addr = sharedState.consumeAddressIfMapped(position);
            if (addr >= NULL_ADDRESS) {
                asyncStats++;
            }
            if (addr <= NULL_ADDRESS) {
                syncStats++;
                addr = baseMapper.mapInternal(position, mappingSize, mode);
                if (addr == NULL_ADDRESS) {
                    return NULL_ADDRESS;
                }
            }
            //NOTE: a region mapped only if it exists is no sequential access, and mapping ahead from it would extend
            //      the file beyond what exists
            if (mode != MappingMode.MAP_IF_EXISTS) {
                mapAhead(position);
            }
            return addr;
        }

        @Override
        public void unmapInternal(final long position, final long address, final int mappingSize) {
            baseMapper.unmapInternal(position, address, mappingSize);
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

        @Override
        public void close() {
            if (!isClosed()) {
                asyncMapperRunner.stop();
                sharedState.unmapAll(asyncMapper.fileMapper());
                baseMapper.close();
            }
        }

        @Override
        public RegionMetrics regionMetrics() {
            return AsyncRunAheadRegionMapper.this.regionMetrics();
        }

        @Override
        public String toString() {
            return "AheadMapper:baseMapper=" + baseMapper;
        }
    }

    /**
     * Maps ahead on the runtime thread, through its own file mapper for the thread, and touches ahead of the
     * requester's position if the toucher is not null
     */
    private record AsyncMapper(FileMapper fileMapper, SharedState sharedState, AheadToucher toucher)
            implements StoppableRecurring {
        AsyncMapper {
            requireNonNull(fileMapper);
            requireNonNull(sharedState);
        }

        @Override
        public int execute() {
            final int mapped = sharedState.mapNext(fileMapper, toucher);
            return toucher == null ? mapped : mapped + toucher.touch(fileMapper);
        }

        /** Maps nothing ahead any more, its mappings are unmapped by the closing thread */
        @Override
        public boolean finish() {
            return true;
        }
    }

    /**
     * The slots handed between the requester and the mapping thread, one entry of 256 bytes per slot, aligned to 128:
     * the ownership flag on the entry's second cache line, the slot's record (requested sequence and position, mapped
     * position and address) on its third, so that no two entries share a cache line or a 128-byte pair, and the
     * mapping thread spinning on the flags never reads a line with a record. The record is accessed with plain reads
     * and writes by the slot's owner, piggybacking on the release and acquire of the flag handing the slot over.
     */
    private static final class SharedState {
        static final long NULL_SEQUENCE = 0;
        static final int ENTRY_LENGTH = 4 * CACHE_LINE_LENGTH;
        static final int OWNERSHIP_OFFSET = CACHE_LINE_LENGTH;
        static final int RECORD_OFFSET = 2 * CACHE_LINE_LENGTH;
        static final int OWNED_BY_REQUESTER = 0;
        static final int OWNED_BY_MAPPER = 1;
        static final int REQ_SEQUENCE_OFFSET = 0;
        static final int REQ_POSITION_OFFSET = 1;
        static final int MAP_POSITION_OFFSET = 2;
        static final int MAP_ADDRESS_OFFSET = 3;
        final MutableMemoryBuffer entries;
        final int slots;
        final int indexMask;
        final RegionMetrics regionMetrics;
        final int regionSizeShift;
        final TouchAheadMode touchAheadMode;

        SharedState(final int aheadCache, final RegionMetrics regionMetrics, final TouchAheadMode touchAheadMode) {
            final int regionSize = regionMetrics.regionSize();
            validatePowerOfTwo("Ahead cache size", aheadCache);
            validatePowerOfTwo("Region size", regionSize);
            this.regionMetrics = regionMetrics;
            this.touchAheadMode = touchAheadMode;
            entries = MemoryBuffers.allocateDirect(aheadCache * ENTRY_LENGTH, PADDING_LENGTH);
            slots = aheadCache;
            indexMask = aheadCache - 1;
            regionSizeShift = Integer.SIZE - Integer.numberOfLeadingZeros(regionSize - 1);
            for (int i = 0; i < aheadCache; i++) {
                put(i, REQ_SEQUENCE_OFFSET, NULL_SEQUENCE);
                put(i, REQ_POSITION_OFFSET, NULL_POSITION);
                put(i, MAP_POSITION_OFFSET, NULL_POSITION);
                put(i, MAP_ADDRESS_OFFSET, NULL_ADDRESS);
            }
        }

        int ownershipOffset(final int index) {
            return ENTRY_LENGTH * index + OWNERSHIP_OFFSET;
        }

        private long get(final int index, final int field) {
            return entries.getLong(recordOffset(index, field));
        }

        private void put(final int index, final int field, final long value) {
            entries.putLong(recordOffset(index, field), value);
        }

        private static int recordOffset(final int index, final int field) {
            return ENTRY_LENGTH * index + RECORD_OFFSET + field * Long.BYTES;
        }

        void assignToMapper(final int index) {
            entries.putIntRelease(ownershipOffset(index), OWNED_BY_MAPPER);
        }

        void assignToRequester(final int index) {
            entries.putIntRelease(ownershipOffset(index), OWNED_BY_REQUESTER);
        }

        boolean isOwnedByMapper(final int index) {
            return entries.getIntAcquire(ownershipOffset(index)) == OWNED_BY_MAPPER;
        }

        boolean isOwnedByRequester(final int index) {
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

        boolean isMapped(final int index, final long position) {
            return get(index, MAP_POSITION_OFFSET) == position && isOwnedByRequester(index) &&
                    get(index, MAP_POSITION_OFFSET) == position;
        }

        private int indexForPosition(final long position) {
            return (int)(indexMask & (position >>> regionSizeShift));
        }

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

        /** Requests mapping the position as the given request, unless requested or mapped already */
        boolean requestMapping(final long position, final long sequence) {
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
            assignToMapper(index);
            return true;
        }

        int mapNext(final FileMapper fileMapper, final AheadToucher toucher) {
            final int index = indexOfMinRequestSequence();
            if (index >= 0) {
                map(fileMapper, toucher, index);
                return 1;
            }
            return 0;
        }

        private int indexOfMinRequestSequence() {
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

        private void map(final FileMapper fileMapper, final AheadToucher toucher, final int index) {
            final long req = get(index, REQ_POSITION_OFFSET);
            final long pos = get(index, MAP_POSITION_OFFSET);
            if (pos != req) {
                final long addr = get(index, MAP_ADDRESS_OFFSET);
                if (addr != NULL_ADDRESS) {
                    assert pos != NULL_POSITION;
                    fileMapper.unmap(pos, addr, regionMetrics.mappingSize());
                    put(index, MAP_POSITION_OFFSET, NULL_POSITION);
                    put(index, MAP_ADDRESS_OFFSET, NULL_ADDRESS);
                } else {
                    assert pos == NULL_POSITION;
                }
                if (req != NULL_POSITION) {
                    long mappedAddr;
                    try {
                        //NOTE: touched, mapped ahead on the mapping thread before the requester uses it: whole, or
                        //      with touch-ahead only its head, the rest ahead of the requester's position, or not
                        mappedAddr = fileMapper.map(req, regionMetrics.mappingSize(),
                                touchAheadMode == TouchAheadMode.REGION ? MappingMode.MAP_AND_TOUCH
                                        : MappingMode.MAP_OR_CREATE);
                        if (touchAheadMode == TouchAheadMode.ADAPTIVE && mappedAddr > NULL_ADDRESS) {
                            toucher.touchHead(mappedAddr);
                        }
                    } catch (final RuntimeException e) {
                        //NOTE: mapping ahead is speculative, the requester maps synchronously when needed and gets
                        //      the error then; the slot must be handed back to the requester in any case
                        mappedAddr = NULL_ADDRESS;
                    }
                    put(index, MAP_ADDRESS_OFFSET, Math.max(mappedAddr, NULL_ADDRESS));
                    put(index, MAP_POSITION_OFFSET, req);
                }
            }
            assignToRequester(index);
        }

        void unmapAll(final FileMapper fileMapper) {
            for (int i = 0; i < slots; i++) {
                final long pos = get(i, MAP_POSITION_OFFSET);
                final long addr = get(i, MAP_ADDRESS_OFFSET);
                put(i, REQ_SEQUENCE_OFFSET, NULL_SEQUENCE);
                put(i, REQ_POSITION_OFFSET, NULL_POSITION);
                put(i, MAP_POSITION_OFFSET, NULL_POSITION);
                put(i, MAP_ADDRESS_OFFSET, NULL_ADDRESS);
                if (pos != NULL_POSITION && addr != NULL_ADDRESS) {
                    fileMapper.unmap(pos, addr, regionMetrics.mappingSize());
                }
            }
        }
    }
}
