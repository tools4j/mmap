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
import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.core.config.CoreConfigurations;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;
import org.tools4j.mmap.core.unsafe.Unsafe;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.AsyncRuntime;
import org.tools4j.mmap.mapping.api.RegionMetrics;
import org.tools4j.mmap.mapping.config.MappingConfigurations;
import org.tools4j.mmap.mapping.impl.RecurringRunner;
import org.tools4j.mmap.mapping.impl.RecurringRunner.StoppableRecurring;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.core.internal.CacheLines.CACHE_LINE_LENGTH;
import static org.tools4j.mmap.core.internal.Validations.validatePowerOfTwo;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_ADDRESS;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateCloseTimeout;

/**
 * A direct region mapper that delegates mapping operations synchronously to the underlying {@link FileMapper} and
 * performs unmapping operations asynchronously in another thread. Closing stops the unmapping task within the close
 * timeout, gracefully first, unmapping the pending regions, see {@link RecurringRunner}.
 */
@Unsafe
record SyncRegionMapperAsyncUnmapper(AsyncRuntime asyncRuntime,
                                     FileMapper fileMapper,
                                     RegionMetrics regionMetrics,
                                     AsyncUnmapper asyncUnmapper) implements DirectRegionMapper {

    public SyncRegionMapperAsyncUnmapper(final AsyncRuntime asyncRuntime,
                                         final FileMapper fileMapper,
                                         final RegionMetrics regionMetrics,
                                         final int unmapCacheSize) {
        this(asyncRuntime, fileMapper, regionMetrics, unmapCacheSize,
                MappingConfigurations.defaultUnmappingCloseTimeoutNanos(), CoreConfigurations.defaultErrorListener());
    }

    public SyncRegionMapperAsyncUnmapper(final AsyncRuntime asyncRuntime,
                                         final FileMapper fileMapper,
                                         final RegionMetrics regionMetrics,
                                         final int unmapCacheSize,
                                         final long closeTimeoutNanos,
                                         final ErrorListener errorListener) {
        this(asyncRuntime, fileMapper, regionMetrics, startAsyncUnmapper(asyncRuntime, fileMapper, regionMetrics,
                unmapCacheSize, closeTimeoutNanos, errorListener));
    }

    SyncRegionMapperAsyncUnmapper(final AsyncRuntime asyncRuntime,
                                  final FileMapper fileMapper,
                                  final RegionMetrics regionMetrics,
                                  final AsyncUnmapper asyncUnmapper) {
        this.asyncRuntime = requireNonNull(asyncRuntime);
        this.fileMapper = requireNonNull(fileMapper);
        this.regionMetrics = requireNonNull(regionMetrics);
        this.asyncUnmapper = requireNonNull(asyncUnmapper);
    }

    private static AsyncUnmapper startAsyncUnmapper(final AsyncRuntime asyncRuntime,
                                                    final FileMapper fileMapper,
                                                    final RegionMetrics regionMetrics,
                                                    final int unmapCacheSize,
                                                    final long closeTimeoutNanos,
                                                    final ErrorListener errorListener) {
        validatePowerOfTwo("Unmap cache size", unmapCacheSize);
        validateCloseTimeout(closeTimeoutNanos);
        return new AsyncUnmapper(asyncRuntime, fileMapper, regionMetrics, unmapCacheSize, closeTimeoutNanos,
                errorListener);
    }

    @Override
    public FileMapper fileMapper() {
        return fileMapper;
    }

    @Override
    public RegionMetrics regionMetrics() {
        return regionMetrics;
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
        if (!asyncUnmapper.unmap(position, address)) {
            fileMapper.unmap(position, address, mappingSize);
        }
    }

    @Override
    public boolean isClosed() {
        return fileMapper.isClosed();
    }

    @Override
    public void close() {
        if (!isClosed()) {
            asyncUnmapper.runner.stop();
            fileMapper.close();
        }
    }

    @Override
    public String toString() {
        return "SyncRegionMapperAsyncUnmapper" +
                ":fileMapper=" + fileMapper +
                "|regionMetrics=" + regionMetrics +
                "|unmappingCacheSize=" + (asyncUnmapper.ringMask + 1) +
                "|closed=" + isClosed();
    }

    private static final class AsyncUnmapper implements StoppableRecurring, Describable {
        private static final int PRODUCER_OFFSET = CACHE_LINE_LENGTH;
        private static final int CONSUMER_OFFSET = 3 * CACHE_LINE_LENGTH;
        private static final int HEADER_LENGTH = 5 * CACHE_LINE_LENGTH;
        static final int RECORD_LENGTH = Long.BYTES + Long.BYTES;
        static final int RECORD_SHIFT = 4;
        final FileMapper fileMapper;
        final RegionMetrics regionMetrics;
        final int ringMask;
        final MutableMemoryBuffer buffer;//header, then pos/addr pairs
        final RecurringRunner runner;

        /** Starts unmapping on the given runtime, registering last with all other fields assigned */
        AsyncUnmapper(final AsyncRuntime asyncRuntime, final FileMapper fileMapper, final RegionMetrics regionMetrics,
                      final int unmapCacheSize, final long closeTimeoutNanos, final ErrorListener errorListener) {
            this.fileMapper = requireNonNull(fileMapper);
            this.regionMetrics = requireNonNull(regionMetrics);
            this.ringMask = unmapCacheSize - 1;
            this.buffer = MemoryBuffers.allocateDirect(HEADER_LENGTH + unmapCacheSize * RECORD_LENGTH,
                    CACHE_LINE_LENGTH);
            //NOTE: the runtime thread never reads the runner
            this.runner = RecurringRunner.start(asyncRuntime, this, closeTimeoutNanos, false, this, errorListener);
        }

        private int ringIndex(final int index) {
            return index & ringMask;
        }

        private int offset(final int index) {
            return HEADER_LENGTH + (index << RECORD_SHIFT);
        }

        @Override
        public int execute() {
            return tryUnmapOne();
        }

        /** Unmaps one pending region per step, finished once none is pending */
        @Override
        public boolean finish() {
            return tryUnmapOne() == 0;
        }

        private int tryUnmapOne() {
            final int ixProducer = buffer.getIntAcquire(PRODUCER_OFFSET);
            final int ixConsumer = buffer.getInt(CONSUMER_OFFSET);
            if (ixProducer == ixConsumer) {
                return 0;
            }
            final int ixConsumerNew = ringIndex(ixConsumer + 1);
            final int offset = offset(ixConsumer);
            final long pos = buffer.getLong(offset);
            final long addr = buffer.getLong(offset + Long.BYTES);
            buffer.setMemory(offset, Long.BYTES + Long.BYTES, (byte)0);
            buffer.putIntRelease(CONSUMER_OFFSET, ixConsumerNew);
            fileMapper.unmap(pos, addr, regionMetrics.mappingSize());
            return 1;
        }

        boolean unmap(final long position, final long address) {
            final int ixConsumer = buffer.getIntAcquire(CONSUMER_OFFSET);
            final int ixProducer = buffer.getInt(PRODUCER_OFFSET);
            final int ixProducerNew = ringIndex(ixProducer + 1);
            if (ixProducerNew != ixConsumer) {
                final int offset = offset(ixProducer);
                buffer.putLong(offset, position);
                buffer.putLong(offset + Long.BYTES, address);
                buffer.putIntRelease(PRODUCER_OFFSET, ixProducerNew);
                return true;
            }
            return false;
        }

        @Override
        public StringBuilder describeTo(final StringBuilder sb) {
            return sb.append("AsyncUnmapper:fileMapper=").append(fileMapper)
                    .append("|unmappingCacheSize=").append(ringMask + 1);
        }

        @Override
        public String toString() {
            return Describable.describe(this);
        }
    }
}
