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
package org.tools4j.mmap.mapping.impl;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.MockitoAnnotations;
import org.mockito.verification.VerificationMode;
import org.tools4j.mmap.core.base.LifecycleListener;
import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;
import org.tools4j.mmap.mapping.api.AsyncRuntime;
import org.tools4j.mmap.mapping.api.AsyncRuntime.Recurring;
import org.tools4j.mmap.mapping.api.DynamicMapping;
import org.tools4j.mmap.mapping.api.RegionMetrics;
import org.tools4j.mmap.mapping.config.TouchAheadMode;
import org.tools4j.mmap.mapping.unsafe.FileMapper;
import org.tools4j.mmap.mapping.unsafe.MappingMode;
import org.tools4j.mmap.mapping.unsafe.RegionMapper;
import org.tools4j.mmap.mapping.unsafe.RegionMappers;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.notNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_ADDRESS;
import static org.tools4j.mmap.mapping.config.MappingConfigurations.TOUCH_AHEAD_PROPERTY;
import static org.tools4j.mmap.mapping.unsafe.MappingMode.MAP_OR_CREATE;

/**
 * Unit test for {@link org.tools4j.mmap.mapping.unsafe.AsyncRegionMapper AsyncRegionMapper}, created
 * through {@link RegionMappers}.
 */
@SuppressWarnings({"FieldCanBeLocal", "JavadocReference"})
public class AsyncRegionMappersTest {
    private static final int MAX_CACHE_SIZE = 4;//see parameterized test params
    private static final int MAX_DATA_LENGTH = (int)((1 + 2*MAX_CACHE_SIZE) * Constants.REGION_SIZE_GRANULARITY);
    @Mock
    private AsyncRuntime asyncRuntime;
    @Mock
    private FileMapper fileMapper;

    private InOrder inOrder;

    private RegionMapper regionMapper;

    private final List<Recurring> asyncRecurringList = new CopyOnWriteArrayList<>();

    private final int regionSize = (int)Constants.REGION_SIZE_GRANULARITY;
    private final RegionMetrics regionMetrics = new RegionMetricsImpl(regionSize, false, regionSize, false);
    private final int cacheSize = 4;
    private final int lruCacheSize = 0;
    private final int regionsToMapAhead = 1;
    private final int mapAheadCacheSize = 1;
    private final int unmapCacheSize = 4;
    private final boolean deferUnmap = true;

    @BeforeEach
    public void setUp() {
        asyncRecurringList.clear();
        MockitoAnnotations.openMocks(this);
        doAnswer(invocation -> {
            asyncRecurringList.add(invocation.getArgument(0));
            return null;
        }).when(asyncRuntime).register(any());
        doAnswer(invocation -> {
            //noinspection SuspiciousMethodCalls
            asyncRecurringList.remove(invocation.getArgument(0));
            return null;
        }).when(asyncRuntime).deregister(any());
        //the runtime runs while the test or invoker thread executes its tasks
        when(asyncRuntime.isRunning()).thenReturn(true);
        final MutableMemoryBuffer data = MemoryBuffers.allocateDirect(MAX_DATA_LENGTH);
        when(fileMapper.map(anyLong(), eq((long) regionSize), any(MappingMode.class))).thenAnswer(invocation -> {
            final long position = invocation.getArgument(0);
            if (position < 0 || position >= MAX_DATA_LENGTH || (position % regionSize) != 0) {
                return NULL_ADDRESS;
            }
            return data.address() + position;
        });
        when(fileMapper.mappingLimit()).thenReturn(Long.MAX_VALUE);
        final AtomicBoolean closed = new AtomicBoolean();
        when(fileMapper.isClosed()).thenAnswer(invocation -> closed.get());
        doAnswer(invocation -> {
            closed.set(true);
            return null;
        }).when(fileMapper).close();
        //NOTE: no touching ahead, which reads the file mapper's sync count every round
        System.setProperty(TOUCH_AHEAD_PROPERTY, TouchAheadMode.OFF.name());
        try {
            regionMapper = new LoggingRegionMapper(RegionMappers.createAsyncRegionMapper(
                    new LoggingFileMapper(fileMapper), regionMetrics, cacheSize, lruCacheSize, deferUnmap,
                    asyncRuntime, regionsToMapAhead, mapAheadCacheSize, asyncRuntime, unmapCacheSize,
                    LifecycleListener.NO_OP
            ));
        } finally {
            System.clearProperty(TOUCH_AHEAD_PROPERTY);
        }
        inOrder = Mockito.inOrder(asyncRuntime, fileMapper);
        assertEquals(2, asyncRecurringList.size());
    }

    @AfterEach
    public void cleanup() {
        try (final Invoker ignored = startAsyncInvoker()) {
            regionMapper.close();
        }
    }

    @Test
    public void map_and_access_data() {
        //given
        final long position = 456;
        final int offsetInRegion = (int) (position % regionSize);
        final long regionStartPosition = position - offsetInRegion;
        final DynamicMapping mapping = new DynamicMappingImpl(regionMapper, true);

        //when: move to position
        mapping.moveTo(regionStartPosition);
        asyncRecurringList.forEach(Recurring::execute);

        //then: mapped
        inOrder.verify(fileMapper, once()).map(eq(regionStartPosition), eq((long) regionSize), any(MappingMode.class));

        //and: mapped ahead
        for (int i = 0; i < regionsToMapAhead; i++) {
            final long regionPosition = regionStartPosition + (i + 1) * regionSize;
            inOrder.verify(fileMapper, once()).map(eq(regionPosition), eq((long) regionSize), any(MappingMode.class));
        }

        //when: move to same position
        mapping.moveTo(position);

        //then
        inOrder.verify(fileMapper, never()).map(eq(regionStartPosition), eq((long) regionSize), any(MappingMode.class));
        assertEquals(position, mapping.position());
        assertEquals(regionSize - offsetInRegion, mapping.bytesAvailable());

        //when: move again within the same region
        final int offset = 4;
        mapping.moveTo(regionStartPosition + offset, DynamicMapping.STRETCH_LENGTH);

        //then
        inOrder.verify(fileMapper, never()).map(anyLong(), anyLong(), any(MappingMode.class));
        assertEquals(regionStartPosition + offset, mapping.position());
        assertEquals(regionSize - offset, mapping.bytesAvailable());

        //when - wrap again at region start
        mapping.moveTo(regionStartPosition, DynamicMapping.STRETCH_LENGTH);

        //then
        inOrder.verify(fileMapper, never()).map(anyLong(), anyLong(), any(MappingMode.class));
        assertEquals(regionStartPosition, mapping.position());
        assertEquals(regionSize, mapping.bytesAvailable());

        //when: close
        final long address = mapping.buffer().address();
        try (final Invoker ignored = startAsyncInvoker()) {
            mapping.close();
        }

        //then: all unmapped, in no particular order: the async unmapper unmaps the cached region whenever its thread
        //gets to it, at the latest when closing, while the regions mapped ahead are unmapped by the closing thread
        Mockito.verify(fileMapper, once()).unmap(regionStartPosition, address, regionSize);
        for (int i = 0; i < regionsToMapAhead; i++) {
            final long regionPosition = regionStartPosition + (i + 1) * regionSize;
            Mockito.verify(fileMapper, once()).unmap(eq(regionPosition), anyLong(), eq((long) regionSize));
        }
    }

    @Test
    public void map_then_unmap() {
        //given
        final long position = 123;
        final int offsetInRegion = (int) (position % regionSize);
        final long regionStartPosition = position - offsetInRegion;
        final DynamicMapping mapping = new DynamicMappingImpl(regionMapper, true);

        //when: map ahead
        regionMapper.map(regionStartPosition, MAP_OR_CREATE);
        asyncRecurringList.forEach(Recurring::execute);

        //then
        inOrder.verify(fileMapper, once()).map(eq(regionStartPosition), eq((long) regionSize), any(MappingMode.class));
        for (int i = 0; i < regionsToMapAhead; i++) {
            final long regionPosition = regionStartPosition + (i + 1) * regionSize;
            inOrder.verify(fileMapper, once()).map(eq(regionPosition), eq((long) regionSize), any(MappingMode.class));
        }

        //when
        mapping.moveTo(position);

        //then
        inOrder.verify(fileMapper, never()).map(eq(regionStartPosition), eq((long) regionSize), any(MappingMode.class));

        //when - map again within the same region and check if had been mapped
        mapping.moveTo(regionStartPosition);

        //then
        inOrder.verify(fileMapper, never()).map(anyLong(), anyLong(), any(MappingMode.class));

        //when - close to unmap
        long address = mapping.buffer().address();
        try (final Invoker ignored = startAsyncInvoker()) {
            mapping.close();
        }

        //then: the async mapper deregistered before the regions mapped ahead are unmapped, then the async unmapper;
        //the cached region in no particular order, see map_and_access_data
        Mockito.verify(fileMapper, once()).unmap(regionStartPosition, address, regionSize);
        inOrder.verify(asyncRuntime, once()).deregister(notNull());
        for (int i = 0; i < regionsToMapAhead; i++) {
            final long regionPosition = regionStartPosition + (i + 1) * regionSize;
            inOrder.verify(fileMapper, once()).unmap(eq(regionPosition), anyLong(), eq((long) regionSize));
        }
        inOrder.verify(asyncRuntime, once()).deregister(notNull());

        //when - close again should have no effect
        mapping.close();
        mapping.close();

        //then
        inOrder.verify(fileMapper, never()).unmap(anyLong(), anyLong(), anyLong());
    }

    @Test
    public void map_and_remap() {
        //given
        final long position = regionSize + 123;
        final int offsetInRegion = (int) (position % regionSize);
        final long regionStartPosition = position - offsetInRegion;
        final DynamicMapping mapping = new DynamicMappingImpl(regionMapper, true);

        //when
        mapping.moveTo(position);
        asyncRecurringList.forEach(Recurring::execute);

        //then
        inOrder.verify(fileMapper, once()).map(eq(regionStartPosition), eq((long) regionSize), any(MappingMode.class));
        inOrder.verify(fileMapper, never()).unmap(anyLong(), anyLong(), anyLong());

        //and: map ahead, but backwards as position start is >0
        long regionPosition = regionStartPosition;
        for (int i = 0; i < regionsToMapAhead && regionPosition >= 0; i++) {
            regionPosition -= regionSize;
            inOrder.verify(fileMapper, once()).map(eq(regionPosition), eq((long) regionSize), any(MappingMode.class));
        }
        inOrder.verifyNoMoreInteractions();

        //when - map previous region, already mapped
        mapping.moveTo(regionStartPosition - regionSize);
        asyncRecurringList.forEach(Recurring::execute);

        //then
        inOrder.verify(fileMapper, never()).map(anyLong(), anyLong(), any(MappingMode.class));
        inOrder.verify(fileMapper, never()).unmap(anyLong(), anyLong(), anyLong());
    }

    private static VerificationMode once() {
        return Mockito.times(1);
    }

    private final class Invoker implements AutoCloseable {
        final Thread thread = new Thread(this::run, "async-invoker");
        volatile boolean running = true;

        private void run() {
            while (running) {
                asyncRecurringList.forEach(Recurring::execute);
            }
        }

        @Override
        public void close() {
            running = false;
            try {
                thread.join(10_000);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (thread.isAlive()) {
                throw new AssertionError("Async invoker did not stop within 10 seconds");
            }
        }
    }

    Invoker startAsyncInvoker() {
        final Invoker invoker = new Invoker();
        invoker.thread.start();
        return invoker;
    }

}