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
package org.tools4j.mmap.queue.impl;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.tools4j.mmap.core.idle.Idler;
import org.tools4j.mmap.mapping.api.AsyncRuntime;
import org.tools4j.mmap.mapping.config.SharingPolicy;
import org.tools4j.mmap.queue.config.DurabilityConfig;
import org.tools4j.mmap.queue.config.DurabilityConfigurator;
import org.tools4j.mmap.queue.config.QueueConfigurations;
import org.tools4j.mmap.queue.config.RecoveryMode;

import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.tools4j.mmap.queue.impl.DurabilityConfigDefaults.DURABILITY_CONFIG_DEFAULTS;

/**
 * Unit test for {@link DurabilityConfiguratorImpl}, {@link DurabilityConfigImpl} and {@link DurabilityConfigDefaults}.
 */
class DurabilityConfiguratorTest {

    static final Supplier<AsyncRuntime> RUNTIME_A = () -> null;
    static final Supplier<AsyncRuntime> RUNTIME_B = () -> null;

    @AfterEach
    void clearProperties() {
        System.clearProperty(QueueConfigurations.SYNC_INTERVAL_PROPERTY);
        System.clearProperty(QueueConfigurations.ACTIVE_WINDOW_SYNC_INTERVAL_PROPERTY);
        System.clearProperty(QueueConfigurations.MAX_SYNC_LAG_PROPERTY);
        System.clearProperty(QueueConfigurations.MAX_SYNC_ROUND_TIME_PROPERTY);
        System.clearProperty(QueueConfigurations.SYNC_CLOSE_TIMEOUT_PROPERTY);
        System.clearProperty(QueueConfigurations.RECOVERY_MODE_PROPERTY);
        System.clearProperty(QueueConfigurations.SYNCER_RUNTIME_SHARING_POLICY_PROPERTY);
    }

    /** Defaults returning the "unset" sentinel for every value, forcing fallback to system defaults */
    private static DurabilityConfig unsetDefaults() {
        return new DurabilityConfig() {
            @Override
            public long syncIntervalNanos() {
                return -1;
            }

            @Override
            public long activeWindowSyncIntervalNanos() {
                return -1;
            }

            @Override
            public Supplier<? extends AsyncRuntime> syncerRuntimeSupplier() {
                return null;
            }

            @Override
            public long maxSyncLagNanos() {
                return -1;
            }

            @Override
            public long maxSyncRoundTimeNanos() {
                return -1;
            }

            @Override
            public long closeTimeoutNanos() {
                return 0;
            }

            @Override
            public RecoveryMode recoveryMode() {
                return null;
            }

            @Override
            public DurabilityConfig toImmutableDurabilityConfig() {
                throw new UnsupportedOperationException();
            }
        };
    }

    private static DurabilityConfig customDefaults() {
        return new DurabilityConfigImpl(5_000_000, 30_000_000, RUNTIME_A, 7_000_000_000L, 300_000_000L, 3_000_000_000L,
                RecoveryMode.AUTO_TRUNCATE_AT_FIRST_INVALID);
    }

    @Test
    void unsetValuesResolveToSystemDefaults() {
        final DurabilityConfig config = DurabilityConfigurator.configure(unsetDefaults());
        assertEquals(QueueConfigurations.SYNC_INTERVAL_DEFAULT, config.syncIntervalNanos());
        assertEquals(QueueConfigurations.ACTIVE_WINDOW_SYNC_INTERVAL_DEFAULT, config.activeWindowSyncIntervalNanos());
        assertSame(SyncerRuntimes.syncerRuntimeSupplier(SharingPolicy.SHARED), config.syncerRuntimeSupplier());
        assertEquals(QueueConfigurations.MAX_SYNC_LAG_DEFAULT, config.maxSyncLagNanos());
        assertEquals(QueueConfigurations.MAX_SYNC_ROUND_TIME_DEFAULT, config.maxSyncRoundTimeNanos());
        assertEquals(QueueConfigurations.SYNC_CLOSE_TIMEOUT_DEFAULT, config.closeTimeoutNanos());
        assertEquals(QueueConfigurations.RECOVERY_MODE_DEFAULT, config.recoveryMode());
        assertEquals(new DurabilityConfigImpl(), DurabilityConfig.configure().toImmutableDurabilityConfig());
        assertSame(DURABILITY_CONFIG_DEFAULTS, DurabilityConfig.getDefault());
    }

    @Test
    void systemPropertiesDefineDefaults() {
        System.setProperty(QueueConfigurations.SYNC_INTERVAL_PROPERTY, "250us");
        System.setProperty(QueueConfigurations.SYNCER_RUNTIME_SHARING_POLICY_PROPERTY, "INDIVIDUAL");
        assertEquals(250_000, DURABILITY_CONFIG_DEFAULTS.syncIntervalNanos());
        System.setProperty(QueueConfigurations.ACTIVE_WINDOW_SYNC_INTERVAL_PROPERTY, "20ms");
        assertEquals(20_000_000, DURABILITY_CONFIG_DEFAULTS.activeWindowSyncIntervalNanos());
        System.setProperty(QueueConfigurations.ACTIVE_WINDOW_SYNC_INTERVAL_PROPERTY, "-1ms");
        assertThrows(IllegalArgumentException.class, DURABILITY_CONFIG_DEFAULTS::activeWindowSyncIntervalNanos);
        assertSame(SyncerRuntimes.syncerRuntimeSupplier(SharingPolicy.INDIVIDUAL),
                DURABILITY_CONFIG_DEFAULTS.syncerRuntimeSupplier());
        System.setProperty(QueueConfigurations.SYNC_CLOSE_TIMEOUT_PROPERTY, "20s");
        assertEquals(20_000_000_000L, DURABILITY_CONFIG_DEFAULTS.closeTimeoutNanos());
        System.setProperty(QueueConfigurations.MAX_SYNC_LAG_PROPERTY, "90s");
        assertEquals(90_000_000_000L, DURABILITY_CONFIG_DEFAULTS.maxSyncLagNanos());
        System.setProperty(QueueConfigurations.MAX_SYNC_LAG_PROPERTY, "-1s");
        assertThrows(IllegalArgumentException.class, DURABILITY_CONFIG_DEFAULTS::maxSyncLagNanos);
        System.setProperty(QueueConfigurations.MAX_SYNC_ROUND_TIME_PROPERTY, "1s");
        assertEquals(1_000_000_000L, DURABILITY_CONFIG_DEFAULTS.maxSyncRoundTimeNanos());
        System.setProperty(QueueConfigurations.MAX_SYNC_ROUND_TIME_PROPERTY, "-1ms");
        assertThrows(IllegalArgumentException.class, DURABILITY_CONFIG_DEFAULTS::maxSyncRoundTimeNanos);
        System.setProperty(QueueConfigurations.SYNC_INTERVAL_PROPERTY, "-1ms");
        assertThrows(IllegalArgumentException.class, DURABILITY_CONFIG_DEFAULTS::syncIntervalNanos);
        System.setProperty(QueueConfigurations.SYNC_CLOSE_TIMEOUT_PROPERTY, "0");
        assertThrows(IllegalArgumentException.class, DURABILITY_CONFIG_DEFAULTS::closeTimeoutNanos);
        System.setProperty(QueueConfigurations.RECOVERY_MODE_PROPERTY, "AUTO_TRUNCATE_TO_DURABLE");
        assertEquals(RecoveryMode.AUTO_TRUNCATE_TO_DURABLE, DURABILITY_CONFIG_DEFAULTS.recoveryMode());
        System.setProperty(QueueConfigurations.RECOVERY_MODE_PROPERTY, "TRUNCATE");
        assertThrows(IllegalArgumentException.class, DURABILITY_CONFIG_DEFAULTS::recoveryMode);
    }

    @Test
    void valuesAreResolvedFromDefaults() {
        assertEquals(customDefaults(), DurabilityConfigurator.configure(customDefaults())
                .toImmutableDurabilityConfig());
    }

    @Test
    void explicitValuesOverrideDefaultsUntilReset() {
        final DurabilityConfigurator config = DurabilityConfigurator.configure(customDefaults())
                .syncInterval(2, TimeUnit.MILLISECONDS)
                .activeWindowSyncInterval(0, TimeUnit.MILLISECONDS)
                .syncerRuntimeSupplier(RUNTIME_B)
                .maxSyncLag(8, TimeUnit.SECONDS)
                .maxSyncRoundTime(500, TimeUnit.MILLISECONDS)
                .closeTimeout(4, TimeUnit.SECONDS)
                .recoveryMode(RecoveryMode.AUTO_TRUNCATE_TO_DURABLE);
        assertEquals(new DurabilityConfigImpl(2_000_000, 0, RUNTIME_B, 8_000_000_000L, 500_000_000L, 4_000_000_000L,
                RecoveryMode.AUTO_TRUNCATE_TO_DURABLE), config.toImmutableDurabilityConfig());
        config.reset();
        assertEquals(customDefaults(), config.toImmutableDurabilityConfig());
    }

    @Test
    void zeroIntervalSyncsOnRequestOnlyAndNegativeIsRejected() {
        final DurabilityConfigurator config = DurabilityConfigurator.configure(customDefaults());
        assertEquals(0, config.syncInterval(0, TimeUnit.SECONDS).syncIntervalNanos());
        assertThrows(IllegalArgumentException.class, () -> config.syncInterval(-1, TimeUnit.NANOSECONDS));
        assertEquals(0, config.syncIntervalNanos());
    }

    @Test
    void zeroActiveWindowSyncIntervalSyncsInEveryRoundAndNegativeIsRejected() {
        final DurabilityConfigurator config = DurabilityConfigurator.configure(customDefaults());
        assertThrows(IllegalArgumentException.class, () -> config.activeWindowSyncInterval(-1, TimeUnit.NANOSECONDS));
        assertEquals(30_000_000, config.activeWindowSyncIntervalNanos());
        assertEquals(0, config.activeWindowSyncInterval(0, TimeUnit.SECONDS).toImmutableDurabilityConfig()
                .activeWindowSyncIntervalNanos());
        assertThrows(IllegalArgumentException.class, () -> new DurabilityConfigImpl(0, -1, RUNTIME_A, 0, 0, 1,
                RecoveryMode.MANUAL));
    }

    @Test
    void zeroMaxSyncLagDoesNotWarnAndNegativeIsRejected() {
        final DurabilityConfigurator config = DurabilityConfigurator.configure(customDefaults());
        assertThrows(IllegalArgumentException.class, () -> config.maxSyncLag(-1, TimeUnit.SECONDS));
        assertEquals(7_000_000_000L, config.maxSyncLagNanos());
        assertEquals(0, config.maxSyncLag(0, TimeUnit.SECONDS).toImmutableDurabilityConfig().maxSyncLagNanos());
        assertThrows(IllegalArgumentException.class, () -> new DurabilityConfigImpl(0, 1, RUNTIME_A, -1, 0, 1,
                RecoveryMode.MANUAL));
    }

    @Test
    void zeroMaxSyncRoundTimeDoesNotWarnAndNegativeIsRejected() {
        final DurabilityConfigurator config = DurabilityConfigurator.configure(customDefaults());
        assertThrows(IllegalArgumentException.class, () -> config.maxSyncRoundTime(-1, TimeUnit.MILLISECONDS));
        assertEquals(300_000_000L, config.maxSyncRoundTimeNanos());
        assertEquals(0, config.maxSyncRoundTime(0, TimeUnit.SECONDS).toImmutableDurabilityConfig()
                .maxSyncRoundTimeNanos());
        assertThrows(IllegalArgumentException.class, () -> new DurabilityConfigImpl(0, 1, RUNTIME_A, 0, -1, 1,
                RecoveryMode.MANUAL));
    }

    @Test
    void closeTimeoutMustBePositive() {
        final DurabilityConfigurator config = DurabilityConfigurator.configure(customDefaults());
        assertThrows(IllegalArgumentException.class, () -> config.closeTimeout(0, TimeUnit.SECONDS));
        assertThrows(IllegalArgumentException.class, () -> config.closeTimeout(-1, TimeUnit.SECONDS));
        assertEquals(3_000_000_000L, config.closeTimeoutNanos());
        assertThrows(IllegalArgumentException.class, () -> new DurabilityConfigImpl(0, 1, RUNTIME_A, 0, 0, 0,
                RecoveryMode.MANUAL));
    }

    @Test
    void syncerRuntimeMethodsSetTheSupplier() {
        final DurabilityConfigurator config = DurabilityConfigurator.configure(customDefaults());
        for (final SharingPolicy policy : SharingPolicy.values()) {
            assertSame(SyncerRuntimes.syncerRuntimeSupplier(policy), config.syncerRuntime(policy).syncerRuntimeSupplier());
        }
        try (final AsyncRuntime runtime = SyncerRuntimes.newSyncerRuntime(Idler.backoff())) {
            assertSame(runtime, config.syncerRuntime(runtime).syncerRuntimeSupplier().get());
        }
        final Supplier<? extends AsyncRuntime> supplier = config.syncerRuntimeUsing(Idler.backoff())
                .syncerRuntimeSupplier();
        try (final AsyncRuntime first = supplier.get();
             final AsyncRuntime second = supplier.get()) {
            assertNotSame(first, second, "a new runtime per queue instance");
        }
    }

    @Test
    void sharedSyncerRuntimeIsOnePerJvm() {
        final AsyncRuntime shared = SyncerRuntimes.sharedSyncerRuntime();
        assertSame(shared, SyncerRuntimes.syncerRuntimeSupplier(SharingPolicy.SHARED).get());
        assertSame(shared, SyncerRuntimes.sharedSyncerRuntime());
    }
}
