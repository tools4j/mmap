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
import org.tools4j.mmap.core.config.CoreConfigurations;
import org.tools4j.mmap.core.unsafe.Unsafe;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.AsyncRuntime;
import org.tools4j.mmap.mapping.api.RegionMetrics;
import org.tools4j.mmap.mapping.config.MappingConfigurations;
import org.tools4j.mmap.mapping.config.PreTouchMethod;
import org.tools4j.mmap.mapping.config.TouchAheadMode;
import org.tools4j.mmap.mapping.impl.RecurringRunner;

import java.io.File;
import java.util.function.Function;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateCloseTimeout;

/**
 * A region mapper mapping regions ahead on an {@link AsyncRuntime} thread, those likely requested next: regions are
 * mapped ahead if sequential forward or backward requests are detected, but not for random-access patterns, and touched
 * ahead as the {@link TouchAheadMode} says.
 * <p>
 * The {@link AheadMapper} requests the regions and takes them over, mapping those not mapped ahead through another
 * underlying region mapper (usually either a {@link SyncRegionMapper} or a {@link SyncRegionMapperAsyncUnmapper}),
 * below the cache chain; the {@link AheadTask} maps them on the runtime thread, and the {@link AheadToucher} touches
 * them and ahead of the requester's position.
 */
@Unsafe
final class AsyncRegionMapper implements RegionMapper, Describable {

    private final RegionMapper baseMapper;
    private final AheadMapper aheadMapper;
    private final RegionMapper cachingMapper;
    private final LifecycleListener lifecycleListener;
    private final TouchAheadMode touchAheadMode;
    private final AheadToucher toucher;
    private final RecurringRunner aheadTaskRunner;
    private final int mapAhead;

    public AsyncRegionMapper(final AsyncRuntime asyncRuntime,
                             final DirectRegionMapper baseMapper,
                             final Function<? super RegionMapper, ? extends RegionMapper> cacheFactory,
                             final int mapAhead,
                             final int mapAheadCacheSize) {
        this(asyncRuntime, baseMapper, cacheFactory, mapAhead, mapAheadCacheSize,
                MappingConfigurations.defaultLifecycleListener());
    }

    public AsyncRegionMapper(final AsyncRuntime asyncRuntime,
                             final DirectRegionMapper baseMapper,
                             final Function<? super RegionMapper, ? extends RegionMapper> cacheFactory,
                             final int mapAhead,
                             final int mapAheadCacheSize,
                             final LifecycleListener lifecycleListener) {
        this(asyncRuntime, baseMapper, cacheFactory, mapAhead, mapAheadCacheSize,
                MappingConfigurations.defaultTouchAheadMode(), MappingConfigurations.defaultMappingCloseTimeoutNanos(),
                lifecycleListener, CoreConfigurations.defaultErrorListener());
    }

    public AsyncRegionMapper(final AsyncRuntime asyncRuntime,
                             final DirectRegionMapper baseMapper,
                             final Function<? super RegionMapper, ? extends RegionMapper> cacheFactory,
                             final int mapAhead,
                             final int mapAheadCacheSize,
                             final TouchAheadMode touchAheadMode,
                             final long closeTimeoutNanos,
                             final LifecycleListener lifecycleListener,
                             final ErrorListener errorListener) {
        requireNonNull(asyncRuntime);
        requireNonNull(cacheFactory);
        validateCloseTimeout(closeTimeoutNanos);
        final RegionMetrics regionMetrics = baseMapper.regionMetrics();
        final File file = baseMapper.fileMapper().file();
        final boolean writable = baseMapper.accessMode() != AccessMode.READ_ONLY;
        final PreTouchMethod preTouchMethod = MappingConfigurations.defaultPreTouchMethod();
        final TouchAheadMode resolvedTouchAheadMode = touchAheadMode.resolve(file, preTouchMethod);
        this.baseMapper = requireNonNull(baseMapper);
        this.aheadMapper = new AheadMapper(baseMapper, cacheFactory, mapAhead, mapAheadCacheSize);
        this.cachingMapper = aheadMapper.cachingMapper();
        this.lifecycleListener = requireNonNull(lifecycleListener);
        this.touchAheadMode = resolvedTouchAheadMode;
        this.toucher = AheadToucher.create(resolvedTouchAheadMode, preTouchMethod, regionMetrics, writable, file, this,
                errorListener);
        this.mapAhead = mapAhead;
        final AheadTask aheadTask = new AheadTask(FileMappers.forThread(baseMapper.fileMapper()), aheadMapper, toucher);
        //NOTE: the source of the errors while stopping, which only describes this mapper once it is constructed
        this.aheadTaskRunner = RecurringRunner.start(asyncRuntime, aheadTask, closeTimeoutNanos, false, this,
                errorListener);
        lifecycleListener.onOpened(this);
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
    public void unmapInternal(final long position, final long address, final int mappingSize) {
        cachingMapper.unmapInternal(position, address, mappingSize);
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
        return toucher == null ? null : toucher.state();
    }

    @Override
    public boolean isClosed() {
        return baseMapper.isClosed();
    }

    /** Stops the runtime thread's work first, then closes the cache chain, which unmaps the regions mapped ahead */
    @Override
    public void close() {
        if (!isClosed()) {
            aheadTaskRunner.stop();
            cachingMapper.close();
            baseMapper.close();
            lifecycleListener.onClosed(this);
        }
    }

    @Override
    public StringBuilder describeTo(final StringBuilder sb) {
        sb.append("AsyncRegionMapper")
                .append(":mapAhead=").append(mapAhead)
                .append("|cachingMapper=").append(cachingMapper)
                .append("|statistics=");
        aheadMapper.describeStatisticsTo(sb).append("|touchAhead=").append(touchAheadMode);
        return toucher == null ? sb : toucher.describeTo(sb);
    }

    @Override
    public String toString() {
        return Describable.describe(this);
    }
}
