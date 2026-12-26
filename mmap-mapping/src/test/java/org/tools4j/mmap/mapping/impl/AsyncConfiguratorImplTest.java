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
package org.tools4j.mmap.mapping.impl;

import org.junit.jupiter.api.Test;
import org.tools4j.mmap.core.idle.Idler;
import org.tools4j.mmap.mapping.api.AsyncRuntime;
import org.tools4j.mmap.mapping.api.AsyncRuntimeInstances;
import org.tools4j.mmap.mapping.config.AsyncMappingConfig;
import org.tools4j.mmap.mapping.config.AsyncMappingConfigurator;
import org.tools4j.mmap.mapping.config.AsyncUnmappingConfig;
import org.tools4j.mmap.mapping.config.AsyncUnmappingConfigurator;
import org.tools4j.mmap.mapping.config.MappingConfigurations;
import org.tools4j.mmap.mapping.config.SharingPolicy;
import org.tools4j.mmap.mapping.config.TouchAheadMode;

import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * Unit test for {@link AsyncMappingConfiguratorImpl} and {@link AsyncUnmappingConfiguratorImpl} value resolution.
 */
class AsyncConfiguratorImplTest {
    /** Idler parking for 1 ms, so that test runtimes don't keep a CPU busy */
    private static Idler parkingIdler() {
        return Idler.backoff(0, 0, 1_000_000, 1_000_000);
    }

    /** Async mapping defaults returning the "unset" sentinel for every value, forcing fallback to system defaults */
    private static final AsyncMappingConfig UNSET_MAPPING_DEFAULTS = new AsyncMappingConfig() {
        @Override
        public int regionsToMapAhead() {
            return 0;
        }

        @Override
        public int aheadMappingCacheSize() {
            return -1;
        }

        @Override
        public TouchAheadMode touchAheadMode() {
            return null;
        }

        @Override
        public Supplier<? extends AsyncRuntime> mappingRuntimeSupplier() {
            return null;
        }

        @Override
        public long closeTimeoutNanos() {
            return 0;
        }

        @Override
        public AsyncMappingConfig toImmutableConfig() {
            return this;
        }

        @Override
        public String toString() {
            return "UNSET_MAPPING_DEFAULTS";
        }
    };

    /** Async unmapping defaults returning the "unset" sentinel for every value, forcing fallback to system defaults */
    private static final AsyncUnmappingConfig UNSET_UNMAPPING_DEFAULTS = new AsyncUnmappingConfig() {
        @Override
        public int unmappingCacheSize() {
            return 0;
        }

        @Override
        public Supplier<? extends AsyncRuntime> unmappingRuntimeSupplier() {
            return null;
        }

        @Override
        public long closeTimeoutNanos() {
            return 0;
        }

        @Override
        public AsyncUnmappingConfig toImmutableConfig() {
            return this;
        }

        @Override
        public String toString() {
            return "UNSET_UNMAPPING_DEFAULTS";
        }
    };

    @Test
    void explicitZeroAheadMappingCacheSizeOverridesDefaults() {
        final AsyncMappingConfig defaults = AsyncMappingConfig.configure().aheadMappingCacheSize(4);
        assertEquals(4, AsyncMappingConfig.configure(defaults).aheadMappingCacheSize());
        assertEquals(0, AsyncMappingConfig.configure(defaults).aheadMappingCacheSize(0).aheadMappingCacheSize());
    }

    @Test
    void negativeAheadMappingCacheSizeIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> AsyncMappingConfig.configure().aheadMappingCacheSize(-1));
        assertThrows(IllegalArgumentException.class, () -> AsyncMappingConfig.configure().aheadMappingCacheSize(3));
    }

    @Test
    void zeroUnmappingCacheSizeResetsToDefault() {
        final AsyncUnmappingConfig defaults = AsyncUnmappingConfig.configure().unmappingCacheSize(8);
        assertEquals(8, AsyncUnmappingConfig.configure(defaults).unmappingCacheSize());
        assertEquals(16, AsyncUnmappingConfig.configure(defaults).unmappingCacheSize(16).unmappingCacheSize());
        assertEquals(8, AsyncUnmappingConfig.configure(defaults).unmappingCacheSize(16).unmappingCacheSize(0)
                .unmappingCacheSize());
        assertEquals(MappingConfigurations.defaultUnmappingCacheSize(),
                AsyncUnmappingConfig.configure().unmappingCacheSize(0).unmappingCacheSize());
    }

    @Test
    void invalidUnmappingCacheSizeIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> AsyncUnmappingConfig.configure().unmappingCacheSize(-1));
        assertThrows(IllegalArgumentException.class, () -> AsyncUnmappingConfig.configure().unmappingCacheSize(3));
        assertThrows(IllegalArgumentException.class, () -> new AsyncUnmappingConfigImpl(0,
                MappingConfigurations.defaultUnmappingRuntimeSupplier(), 1));
    }

    @Test
    void unmappingRuntimeSupplierFallsBackToUnmappingSystemDefault() {
        final AsyncUnmappingConfig defaultsWithoutRuntime = new AsyncUnmappingConfig() {
            @Override
            public int unmappingCacheSize() {
                return -1;
            }

            @Override
            public Supplier<? extends AsyncRuntime> unmappingRuntimeSupplier() {
                return null;
            }

            @Override
            public long closeTimeoutNanos() {
                return 0;
            }

            @Override
            public AsyncUnmappingConfig toImmutableConfig() {
                return this;
            }
        };
        assertSame(MappingConfigurations.defaultUnmappingRuntimeSupplier(),
                AsyncUnmappingConfig.configure(defaultsWithoutRuntime).unmappingRuntimeSupplier());
    }

    @Test
    void unsetAsyncMappingDefaultsFallBackToSystemDefaults() {
        final AsyncMappingConfigurator config = AsyncMappingConfigurator.configure(UNSET_MAPPING_DEFAULTS);
        assertEquals(MappingConfigurations.defaultRegionsToMapAhead(), config.regionsToMapAhead());
        assertEquals(MappingConfigurations.defaultAheadMappingCacheSize(), config.aheadMappingCacheSize());
        assertSame(MappingConfigurations.defaultTouchAheadMode(), config.touchAheadMode());
        assertSame(MappingConfigurations.defaultMappingRuntimeSupplier(), config.mappingRuntimeSupplier());
        assertEquals(MappingConfigurations.defaultMappingCloseTimeoutNanos(), config.closeTimeoutNanos());
    }

    @Test
    void touchAheadModeIsResolvedFromDefaults() {
        assertSame(TouchAheadMode.OFF, AsyncMappingConfigurator.configure(
                AsyncMappingConfigurator.configure().touchAheadMode(TouchAheadMode.OFF)).touchAheadMode());
        assertThrows(NullPointerException.class, () -> AsyncMappingConfigurator.configure().touchAheadMode(null));
        assertThrows(NullPointerException.class, () -> new AsyncMappingConfigImpl(1, 0, null,
                MappingConfigurations.defaultMappingRuntimeSupplier(), 1));
    }

    @Test
    void unsetAsyncUnmappingDefaultsFallBackToSystemDefaults() {
        final AsyncUnmappingConfigurator config = AsyncUnmappingConfigurator.configure(UNSET_UNMAPPING_DEFAULTS);
        assertEquals(MappingConfigurations.defaultUnmappingCacheSize(), config.unmappingCacheSize());
        assertSame(MappingConfigurations.defaultUnmappingRuntimeSupplier(), config.unmappingRuntimeSupplier());
        assertEquals(MappingConfigurations.defaultUnmappingCloseTimeoutNanos(), config.closeTimeoutNanos());
    }

    @Test
    void closeTimeoutIsResolvedFromDefaultsAndMustBePositive() {
        assertEquals(TimeUnit.SECONDS.toNanos(7), AsyncMappingConfigurator.configure(
                AsyncMappingConfigurator.configure().closeTimeout(7, TimeUnit.SECONDS)).closeTimeoutNanos());
        assertEquals(TimeUnit.MILLISECONDS.toNanos(7), AsyncUnmappingConfigurator.configure(
                AsyncUnmappingConfigurator.configure().closeTimeout(7, TimeUnit.MILLISECONDS)).closeTimeoutNanos());
        assertThrows(IllegalArgumentException.class,
                () -> AsyncMappingConfigurator.configure().closeTimeout(0, TimeUnit.SECONDS));
        assertThrows(IllegalArgumentException.class,
                () -> AsyncUnmappingConfigurator.configure().closeTimeout(-1, TimeUnit.SECONDS));
        assertThrows(IllegalArgumentException.class, () -> new AsyncMappingConfigImpl(1, 0, TouchAheadMode.AUTO,
                MappingConfigurations.defaultMappingRuntimeSupplier(), 0));
    }

    @Test
    void runtimeSupplierIsResolvedFromDefaults() {
        final Supplier<AsyncRuntime> mappingRuntime = AsyncRuntimeInstances::sharedMappingRuntime;
        final Supplier<AsyncRuntime> unmappingRuntime = AsyncRuntimeInstances::sharedUnmappingRuntime;
        assertSame(mappingRuntime, AsyncMappingConfigurator.configure(
                AsyncMappingConfigurator.configure().mappingRuntimeSupplier(mappingRuntime)).mappingRuntimeSupplier());
        assertSame(unmappingRuntime, AsyncUnmappingConfigurator.configure(
                AsyncUnmappingConfigurator.configure().unmappingRuntimeSupplier(unmappingRuntime))
                .unmappingRuntimeSupplier());
    }

    @Test
    void mappingRuntimeSettersInstallSupplier() {
        final AsyncRuntime runtime = mock(AsyncRuntime.class);
        assertSame(runtime, AsyncMappingConfigurator.configure().mappingRuntime(runtime).mappingRuntimeSupplier().get());
        assertSame(AsyncRuntimeInstances.sharedMappingRuntime(), AsyncMappingConfigurator.configure()
                .mappingRuntime(SharingPolicy.SHARED).mappingRuntimeSupplier().get());
        final AsyncMappingConfigurator config = AsyncMappingConfigurator.configure();
        assertThrows(NullPointerException.class, () -> config.mappingRuntime((AsyncRuntime) null));
        assertThrows(NullPointerException.class, () -> config.mappingRuntimeSupplier(null));
        assertThrows(NullPointerException.class, () -> config.mappingRuntimeUsing((Idler) null));
        assertThrows(NullPointerException.class, () -> config.mappingRuntimeUsing((ThreadFactory) null));
    }

    @Test
    void unmappingRuntimeSettersInstallSupplier() {
        final AsyncRuntime runtime = mock(AsyncRuntime.class);
        assertSame(runtime, AsyncUnmappingConfigurator.configure().unmappingRuntime(runtime)
                .unmappingRuntimeSupplier().get());
        assertSame(AsyncRuntimeInstances.sharedUnmappingRuntime(), AsyncUnmappingConfigurator.configure()
                .unmappingRuntime(SharingPolicy.SHARED).unmappingRuntimeSupplier().get());
        final AsyncUnmappingConfigurator config = AsyncUnmappingConfigurator.configure();
        assertThrows(NullPointerException.class, () -> config.unmappingRuntime((AsyncRuntime) null));
        assertThrows(NullPointerException.class, () -> config.unmappingRuntimeSupplier(null));
        assertThrows(NullPointerException.class, () -> config.unmappingRuntimeUsing(null));
    }

    @Test
    void mappingRuntimeUsingIdlerCreatesNewRuntimes() {
        assertCreatesNewRuntimes("mapper-", AsyncMappingConfigurator.configure()
                .mappingRuntimeUsing(parkingIdler()).mappingRuntimeSupplier());
    }

    @Test
    void mappingRuntimeUsingCombinesIdlerAndThreadFactoryInAnyOrder() {
        final AtomicInteger threads = new AtomicInteger();
        final ThreadFactory threadFactory = runnable -> {
            threads.incrementAndGet();
            return new Thread(runnable);
        };
        final Idler idler = parkingIdler();
        for (final AsyncMappingConfigurator config : new AsyncMappingConfigurator[]{
                AsyncMappingConfigurator.configure()
                        .mappingRuntimeUsing(idler).mappingRuntimeUsing(threadFactory),
                AsyncMappingConfigurator.configure()
                        .mappingRuntimeUsing(threadFactory).mappingRuntimeUsing(idler)}) {
            try (final AsyncRuntime runtime = config.mappingRuntimeSupplier().get()) {
                assertTrue(runtime.toString().contains("|idler=" + idler + "|"), runtime::toString);
            }
        }
        assertEquals(2, threads.get());

        //thread factory only: default idler
        try (final AsyncRuntime runtime = AsyncMappingConfigurator.configure().mappingRuntimeUsing(threadFactory)
                .mappingRuntimeSupplier().get()) {
            assertTrue(runtime.toString().contains("|idler=" +
                    MappingConfigurations.defaultMappingRuntimeIdler() + "|"),
                    runtime::toString);
        }
        assertEquals(3, threads.get());

        //another runtime setter discards the combined values
        final AsyncRuntime mockRuntime = mock(AsyncRuntime.class);
        final AsyncMappingConfigurator config = AsyncMappingConfigurator.configure().mappingRuntimeUsing(idler)
                .mappingRuntime(mockRuntime);
        assertSame(mockRuntime, config.mappingRuntimeSupplier().get());
        try (final AsyncRuntime runtime = config.mappingRuntimeUsing(threadFactory).mappingRuntimeSupplier().get()) {
            assertTrue(runtime.toString().contains("|idler=" +
                    MappingConfigurations.defaultMappingRuntimeIdler() + "|"),
                    runtime::toString);
        }
        assertEquals(4, threads.get());
    }

    @Test
    void unmappingRuntimeUsingIdlerCreatesNewRuntimes() {
        assertCreatesNewRuntimes("unmapper-", AsyncUnmappingConfigurator.configure()
                .unmappingRuntimeUsing(parkingIdler()).unmappingRuntimeSupplier());
    }

    private static void assertCreatesNewRuntimes(final String namePrefix,
                                                 final Supplier<? extends AsyncRuntime> runtimeSupplier) {
        final AsyncRuntime runtime1 = runtimeSupplier.get();
        final AsyncRuntime runtime2 = runtimeSupplier.get();
        try {
            assertNotSame(runtime1, runtime2);
            assertTrue(runtime1.isRunning());
            assertTrue(runtime1.toString().startsWith("AsyncRuntimeImpl:thread=" + namePrefix), runtime1.toString());
        } finally {
            runtime1.close();
            runtime2.close();
        }
    }

    @Test
    void toImmutableConfigCopiesResolvedValues() {
        final AsyncMappingConfig mapping = AsyncMappingConfigurator.configure()
                .regionsToMapAhead(3).aheadMappingCacheSize(8).toImmutableConfig();
        assertInstanceOf(AsyncMappingConfigImpl.class, mapping);
        assertEquals(3, mapping.regionsToMapAhead());
        assertEquals(8, mapping.aheadMappingCacheSize());
        final AsyncUnmappingConfig unmapping = AsyncUnmappingConfigurator.configure()
                .unmappingCacheSize(16).toImmutableConfig();
        assertInstanceOf(AsyncUnmappingConfigImpl.class, unmapping);
        assertEquals(16, unmapping.unmappingCacheSize());
    }

    @Test
    void toStringShowsUnresolvedValuesAndDefaults() {
        assertEquals("AsyncMappingConfiguratorImpl:regionsToMapAhead=3|aheadMappingCacheSize=-1" +
                        "|touchAheadMode=unset|closeTimeout=unset|defaults=UNSET_MAPPING_DEFAULTS",
                AsyncMappingConfigurator.configure(UNSET_MAPPING_DEFAULTS).regionsToMapAhead(3).toString());
        assertEquals("AsyncUnmappingConfiguratorImpl:unmappingCacheSize=0|closeTimeout=250ms" +
                        "|defaults=UNSET_UNMAPPING_DEFAULTS",
                AsyncUnmappingConfigurator.configure(UNSET_UNMAPPING_DEFAULTS)
                        .closeTimeout(250, TimeUnit.MILLISECONDS).toString());
    }
}
