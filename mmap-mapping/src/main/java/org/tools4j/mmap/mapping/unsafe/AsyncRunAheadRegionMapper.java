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
import org.tools4j.mmap.core.internal.FileChannels;
import org.tools4j.mmap.core.internal.PageAdviceResult;
import org.tools4j.mmap.core.internal.Pages;
import org.tools4j.mmap.core.unsafe.Unsafe;
import org.tools4j.mmap.core.unsafe.UnsafeAccess;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.AsyncRuntime;
import org.tools4j.mmap.mapping.api.RegionMetrics;
import org.tools4j.mmap.mapping.config.MappingConfigurations;
import org.tools4j.mmap.mapping.impl.RecurringRunner;
import org.tools4j.mmap.mapping.impl.RecurringRunner.StoppableRecurring;

import java.util.concurrent.atomic.AtomicBoolean;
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
    private final TouchAheadCursor touchAheadCursor;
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
                MappingConfigurations.defaultMappingCloseTimeoutNanos(), lifecycleListener,
                CoreConfigurations.defaultErrorListener());
    }

    public AsyncRunAheadRegionMapper(final AsyncRuntime asyncRuntime,
                                     final DirectRegionMapper baseMapper,
                                     final Function<? super RegionMapper, ? extends RegionMapper> cacheFactory,
                                     final int mapAhead,
                                     final int mapAheadCacheSize,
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
        final boolean writable = baseMapper.accessMode() != AccessMode.READ_ONLY;
        final String touchAhead = MappingConfigurations.defaultTouchAhead();
        final AheadToucher toucher = AheadToucher.create(touchAhead, regionMetrics, writable, this, errorListener);
        this.sharedState = new SharedState(cacheSize, regionMetrics,
                MappingConfigurations.TOUCH_AHEAD_WHOLE.equals(touchAhead), toucher);
        this.touchAheadCursor = toucher == null ? null : toucher.cursor;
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
    public TouchAheadCursor touchAheadCursor() {
        return touchAheadCursor;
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
        return asyncMapper.toucher() == null ? sb : asyncMapper.toucher().describeTo(sb.append("|touchAhead="));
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
        public TouchAheadCursor touchAheadCursor() {
            return RegionMapper.super.touchAheadCursor();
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
            final int mapped = sharedState.mapNext(fileMapper);
            return toucher == null ? mapped : mapped + toucher.touch();
        }

        /** Maps nothing ahead any more, its mappings are unmapped by the closing thread */
        @Override
        public boolean finish() {
            return true;
        }
    }

    /**
     * Touches the pages ahead of the requester's position through {@code madvise} on the runtime thread, in the
     * requester's own mapping of its current region, not beyond the mapping; from the page after the position's
     * again after a new region or a move back, and from the position's page after a sync, which write-protects pages.
     * The distance adapts to the requester's progress between two rounds: the factor times its recent peak, decaying
     * by a fraction with every round the requester advanced, between the min and max distance; or to its rate in
     * bytes per nanosecond times a lead time, the rate being a peak decaying with a half-life, or an average plus four
     * times its mean deviation (Jacobson's estimator of TCP's retransmission timeout), moving with the half-life and
     * half of it, so that both adapt in time rather than per sample, each sample spanning at least 8 pages; at most a
     * chunk per round if
     * limited, so that no single call keeps the requester's pages busy for long.
     * <p>
     * Prototype: the region is not held while touched, as {@code madvise} on an address no longer mapped fails
     * rather than crashes; an address mapped again meanwhile is populated in vain. State and statistics are plain,
     * runtime thread only, read for describing after the runner stopped.
     */
    private static final class AheadToucher {
        private enum Adaptation {
            FIXED, ROUNDS, RATE_PEAK, RATE_EMA
        }
        private static final int PAGE_SIZE = UnsafeAccess.pageSize();
        private static final AtomicBoolean REPORTED = new AtomicBoolean();
        /** A requester not advancing for longer is pausing, its next progress is no rate sample */
        private static final long IDLE_NANOS = 10_000_000;
        private static final double LN_2 = Math.log(2);
        /** The least progress of a rate sample, as the position is published once per page */
        private static final long SAMPLE_BYTES = 8L * PAGE_SIZE;
        final TouchAheadCursor cursor = new TouchAheadCursor();
        private final Adaptation adaptation;
        private final int minDistance;
        private final int maxDistance;
        private final int factor;
        private final int decayShift;
        private final long leadNanos;
        private final long halfLifeNanos;
        /** The most bytes populated per round, 0 for no limit */
        private final int chunk;
        private final int regionMask;
        private final int mappingSize;
        private final boolean writable;
        private final Describable owner;
        private final ErrorListener errorListener;
        private boolean unsupported;
        private int distance;
        private long peak;
        private long previousPosition = NULL_POSITION;
        private long previousNanos;
        private long windowPosition;
        private long windowNanos;
        private double rate;
        private double rateDeviation;
        private long touchedAddress = NULL_ADDRESS;
        private long touchedFrom;
        private long touchedEnd;
        private long syncCount;
        private int maxDistanceUsed;
        private long distanceSum;
        private long adaptations;

        private AheadToucher(final Adaptation adaptation, final int minDistance, final int maxDistance,
                             final int factor, final int decayShift, final long leadNanos, final long halfLifeNanos,
                             final int chunk, final RegionMetrics regionMetrics, final boolean writable,
                             final Describable owner, final ErrorListener errorListener) {
            if (minDistance > maxDistance) {
                throw new IllegalArgumentException("Touch-ahead min distance " + minDistance +
                        " exceeds max distance " + maxDistance);
            }
            this.adaptation = requireNonNull(adaptation);
            this.minDistance = minDistance;
            this.maxDistance = maxDistance;
            this.factor = factor;
            this.decayShift = decayShift;
            this.leadNanos = leadNanos;
            this.halfLifeNanos = Math.max(1, halfLifeNanos);
            this.chunk = chunk;
            this.regionMask = regionMetrics.regionSize() - 1;
            this.mappingSize = regionMetrics.mappingSize();
            this.writable = writable;
            this.owner = requireNonNull(owner);
            this.errorListener = requireNonNull(errorListener);
            this.distance = minDistance;
            this.maxDistanceUsed = minDistance;
        }

        /**
         * Returns the toucher for the touch-ahead property value, null for {@code WHOLE} and {@code NONE}: adaptive
         * per round for {@code AUTO}, to the rate for {@code RATE_PEAK} and {@code RATE_EMA}, fixed at a distance in
         * bytes otherwise
         */
        static AheadToucher create(final String touchAhead, final RegionMetrics regionMetrics, final boolean writable,
                                   final Describable owner, final ErrorListener errorListener) {
            if (MappingConfigurations.TOUCH_AHEAD_WHOLE.equals(touchAhead) ||
                    MappingConfigurations.TOUCH_AHEAD_NONE.equals(touchAhead)) {
                return null;
            }
            final int mappingSize = regionMetrics.mappingSize();
            final int chunk = MappingConfigurations.defaultTouchAheadChunk();
            final int chunkPages = chunk == 0 ? 0 : pages(chunk, mappingSize);
            final Adaptation adaptation = MappingConfigurations.TOUCH_AHEAD_AUTO.equals(touchAhead) ? Adaptation.ROUNDS
                    : MappingConfigurations.TOUCH_AHEAD_RATE_PEAK.equals(touchAhead) ? Adaptation.RATE_PEAK
                    : MappingConfigurations.TOUCH_AHEAD_RATE_EMA.equals(touchAhead) ? Adaptation.RATE_EMA
                    : Adaptation.FIXED;
            if (adaptation == Adaptation.FIXED) {
                final int fixed = pages(Integer.parseInt(touchAhead), mappingSize);
                return new AheadToucher(adaptation, fixed, fixed, 1, 0, 0, 0, chunkPages, regionMetrics, writable,
                        owner, errorListener);
            }
            final int max = MappingConfigurations.defaultTouchAheadMax();
            return new AheadToucher(adaptation, pages(MappingConfigurations.defaultTouchAheadMin(), mappingSize),
                    pages(max == 0 ? mappingSize : max, mappingSize), MappingConfigurations.defaultTouchAheadFactor(),
                    MappingConfigurations.defaultTouchAheadDecayShift(),
                    MappingConfigurations.defaultTouchAheadLeadMicros() * 1000L,
                    MappingConfigurations.defaultTouchAheadHalfLifeMicros() * 1000L, chunkPages, regionMetrics,
                    writable, owner, errorListener);
        }

        /** The distance in whole pages, at least one page, at most the mapping size */
        private static int pages(final long distance, final int mappingSize) {
            final long pages = Math.max(1, (distance + PAGE_SIZE - 1) / PAGE_SIZE);
            return (int) Math.min(pages * PAGE_SIZE, mappingSize);
        }

        /** Populates the head of a region mapped ahead, which no requester uses yet */
        void touchHead(final long address) {
            if (!unsupported) {
                Pages.populate(address, distance, writable, false);
            }
        }

        /** Returns 1 if pages were touched, else 0 */
        int touch() {
            final long address = cursor.regionAddress();
            if (address == NULL_ADDRESS || unsupported) {
                return 0;
            }
            final long position = cursor.position();
            if (position < 0) {
                return 0;
            }
            adapt(position);
            //NOTE: a position of a later region (racing) still gives a window within this region's mapping
            final long page = (position & regionMask) & -PAGE_SIZE;
            final long sync = FileChannels.syncCount();
            final boolean synced = sync != syncCount;
            //NOTE: the requester faulted its own page in already, unless a sync write-protected it since
            final long from = address + (synced ? page : page + PAGE_SIZE);
            final long to = address + Math.min(page + distance, mappingSize);
            if (address != touchedAddress || from < touchedFrom || synced) {
                touchedAddress = address;
                touchedEnd = from;
                syncCount = sync;
            }
            touchedFrom = from;
            final long start = Math.max(from, touchedEnd);
            if (start >= to) {
                return 0;
            }
            final long end = chunk == 0 ? to : Math.min(to, start + chunk);
            final PageAdviceResult result = Pages.populate(start, end - start, writable, false);
            if (result.unsupported()) {
                unsupported = true;
                if (REPORTED.compareAndSet(false, true)) {
                    errorListener.onWarning(owner, "Touch-ahead is off, as " + result.description());
                }
                return 0;
            }
            touchedEnd = end;
            return 1;
        }

        /** Adapts the distance to the requester's progress since the last round or its rate, if it advanced */
        private void adapt(final long position) {
            if (adaptation == Adaptation.FIXED || position == previousPosition) {
                return;
            }
            if (adaptation == Adaptation.ROUNDS) {
                adaptToRounds(position);
            } else {
                adaptToRate(position);
            }
        }

        private void adaptToRounds(final long position) {
            final long previous = previousPosition;
            previousPosition = position;
            if (previous < 0 || position < previous) {
                return;
            }
            peak = Math.max(position - previous, peak - (peak >>> decayShift));
            useDistance((long) factor * peak);
        }

        /** Samples the rate over a window of at least {@link #SAMPLE_BYTES}, restarted after a pause or move back */
        private void adaptToRate(final long position) {
            final long now = System.nanoTime();
            final long previous = previousPosition;
            final long sinceMove = now - previousNanos;
            previousPosition = position;
            previousNanos = now;
            if (previous < 0 || position < previous || sinceMove > IDLE_NANOS) {
                windowPosition = position;
                windowNanos = now;
                return;
            }
            final long advance = position - windowPosition;
            final long elapsed = now - windowNanos;
            if (advance < SAMPLE_BYTES || elapsed <= 0) {
                return;
            }
            windowPosition = position;
            windowNanos = now;
            final double sample = (double) advance / elapsed;
            final double estimate;
            if (adaptation == Adaptation.RATE_PEAK) {
                rate = Math.max(sample, rate * Math.exp(-LN_2 * elapsed / halfLifeNanos));
                estimate = rate;
            } else {
                final double error = sample - rate;
                rate += error * (1 - Math.exp(-LN_2 * elapsed / halfLifeNanos));
                rateDeviation += (Math.abs(error) - rateDeviation)
                        * (1 - Math.exp(-2 * LN_2 * elapsed / halfLifeNanos));
                estimate = rate + 4 * rateDeviation;
            }
            useDistance((long) Math.min(estimate * leadNanos, maxDistance));
        }

        private void useDistance(final long bytes) {
            distance = Math.max(minDistance, pages(Math.min(bytes, maxDistance), mappingSize));
            maxDistanceUsed = Math.max(maxDistanceUsed, distance);
            distanceSum += distance;
            adaptations++;
        }

        StringBuilder describeTo(final StringBuilder sb) {
            return sb.append("(adaptation=").append(adaptation)
                    .append("|min=").append(minDistance)
                    .append("|max=").append(maxDistance)
                    .append("|factor=").append(factor)
                    .append("|decayShift=").append(decayShift)
                    .append("|leadNanos=").append(leadNanos)
                    .append("|halfLifeNanos=").append(halfLifeNanos)
                    .append("|chunk=").append(chunk)
                    .append("|maxUsed=").append(maxDistanceUsed)
                    .append("|avgUsed=").append(adaptations == 0 ? distance : distanceSum / adaptations)
                    .append(')');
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
        /** Whether regions mapped ahead are pre-touched whole */
        final boolean touchWhole;
        /** The toucher, populating the head of regions mapped ahead, or null */
        final AheadToucher toucher;

        SharedState(final int aheadCache, final RegionMetrics regionMetrics, final boolean touchWhole,
                    final AheadToucher toucher) {
            final int regionSize = regionMetrics.regionSize();
            validatePowerOfTwo("Ahead cache size", aheadCache);
            validatePowerOfTwo("Region size", regionSize);
            this.regionMetrics = regionMetrics;
            entries = MemoryBuffers.allocateDirect(aheadCache * ENTRY_LENGTH, PADDING_LENGTH);
            slots = aheadCache;
            indexMask = aheadCache - 1;
            regionSizeShift = Integer.SIZE - Integer.numberOfLeadingZeros(regionSize - 1);
            this.touchWhole = touchWhole;
            this.toucher = toucher;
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

        int mapNext(final FileMapper fileMapper) {
            final int index = indexOfMinRequestSequence();
            if (index >= 0) {
                map(fileMapper, index);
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

        private void map(final FileMapper fileMapper, final int index) {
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
                                touchWhole ? MappingMode.MAP_AND_TOUCH : MappingMode.MAP_OR_CREATE);
                        if (toucher != null && mappedAddr > NULL_ADDRESS) {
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
