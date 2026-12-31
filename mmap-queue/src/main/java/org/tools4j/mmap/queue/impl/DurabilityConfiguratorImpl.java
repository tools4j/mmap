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
package org.tools4j.mmap.queue.impl;

import org.tools4j.mmap.core.idle.Idler;
import org.tools4j.mmap.mapping.api.AsyncRuntime;
import org.tools4j.mmap.mapping.config.SharingPolicy;
import org.tools4j.mmap.queue.config.DurabilityConfig;
import org.tools4j.mmap.queue.config.DurabilityConfigurator;
import org.tools4j.mmap.queue.config.RecoveryMode;

import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.tools4j.mmap.core.internal.SystemProperties.formatDurationNanos;
import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateCloseTimeout;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultActiveWindowSyncIntervalNanos;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultMaxSyncLagNanos;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultMaxSyncRoundTimeNanos;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultRecoveryMode;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultSyncCloseTimeoutNanos;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultSyncIntervalNanos;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultSyncerRuntimeSupplier;
import static org.tools4j.mmap.queue.impl.DurabilityConfigDefaults.DURABILITY_CONFIG_DEFAULTS;
import static org.tools4j.mmap.queue.impl.QueueValidations.validateActiveWindowSyncInterval;
import static org.tools4j.mmap.queue.impl.QueueValidations.validateMaxSyncLag;
import static org.tools4j.mmap.queue.impl.QueueValidations.validateMaxSyncRoundTime;
import static org.tools4j.mmap.queue.impl.QueueValidations.validateSyncInterval;

public class DurabilityConfiguratorImpl implements DurabilityConfigurator {
    private final DurabilityConfig defaults;
    private long syncIntervalNanos;
    private long activeWindowSyncIntervalNanos;
    private Supplier<? extends AsyncRuntime> syncerRuntimeSupplier;
    private long maxSyncLagNanos;
    private long maxSyncRoundTimeNanos;
    private long closeTimeoutNanos;
    private RecoveryMode recoveryMode;

    public DurabilityConfiguratorImpl() {
        this(DURABILITY_CONFIG_DEFAULTS);
    }

    public DurabilityConfiguratorImpl(final DurabilityConfig defaults) {
        this.defaults = requireNonNull(defaults);
        reset();
    }

    @Override
    public DurabilityConfigurator reset() {
        syncIntervalNanos = -1;
        activeWindowSyncIntervalNanos = -1;
        syncerRuntimeSupplier = null;
        maxSyncLagNanos = -1;
        maxSyncRoundTimeNanos = -1;
        closeTimeoutNanos = 0;
        recoveryMode = null;
        return this;
    }

    @Override
    public long syncIntervalNanos() {
        if (syncIntervalNanos < 0) {
            syncIntervalNanos = defaults.syncIntervalNanos();
        }
        if (syncIntervalNanos < 0) {
            syncIntervalNanos = defaultSyncIntervalNanos();
        }
        return syncIntervalNanos;
    }

    @Override
    public DurabilityConfigurator syncInterval(final long interval, final TimeUnit unit) {
        final long nanos = unit.toNanos(interval);
        validateSyncInterval(nanos);
        this.syncIntervalNanos = nanos;
        return this;
    }

    @Override
    public long activeWindowSyncIntervalNanos() {
        if (activeWindowSyncIntervalNanos < 0) {
            activeWindowSyncIntervalNanos = defaults.activeWindowSyncIntervalNanos();
        }
        if (activeWindowSyncIntervalNanos < 0) {
            activeWindowSyncIntervalNanos = defaultActiveWindowSyncIntervalNanos();
        }
        return activeWindowSyncIntervalNanos;
    }

    @Override
    public DurabilityConfigurator activeWindowSyncInterval(final long interval, final TimeUnit unit) {
        final long nanos = unit.toNanos(interval);
        validateActiveWindowSyncInterval(nanos);
        this.activeWindowSyncIntervalNanos = nanos;
        return this;
    }

    @Override
    public Supplier<? extends AsyncRuntime> syncerRuntimeSupplier() {
        if (syncerRuntimeSupplier == null) {
            syncerRuntimeSupplier = defaults.syncerRuntimeSupplier();
        }
        if (syncerRuntimeSupplier == null) {
            syncerRuntimeSupplier = defaultSyncerRuntimeSupplier();
        }
        return syncerRuntimeSupplier;
    }

    @Override
    public DurabilityConfigurator syncerRuntime(final AsyncRuntime syncerRuntime) {
        requireNonNull(syncerRuntime);
        return syncerRuntimeSupplier(() -> syncerRuntime);
    }

    @Override
    public DurabilityConfigurator syncerRuntime(final SharingPolicy sharingPolicy) {
        return syncerRuntimeSupplier(SyncerRuntimes.syncerRuntimeSupplier(sharingPolicy));
    }

    @Override
    public DurabilityConfigurator syncerRuntimeSupplier(final Supplier<? extends AsyncRuntime> syncerRuntimeSupplier) {
        this.syncerRuntimeSupplier = requireNonNull(syncerRuntimeSupplier);
        return this;
    }

    @Override
    public DurabilityConfigurator syncerRuntimeUsing(final Idler idler) {
        requireNonNull(idler);
        return syncerRuntimeSupplier(() -> SyncerRuntimes.newSyncerRuntime(idler));
    }

    @Override
    public long maxSyncLagNanos() {
        if (maxSyncLagNanos < 0) {
            maxSyncLagNanos = defaults.maxSyncLagNanos();
        }
        if (maxSyncLagNanos < 0) {
            maxSyncLagNanos = defaultMaxSyncLagNanos();
        }
        return maxSyncLagNanos;
    }

    @Override
    public DurabilityConfigurator maxSyncLag(final long maxSyncLag, final TimeUnit unit) {
        final long nanos = unit.toNanos(maxSyncLag);
        validateMaxSyncLag(nanos);
        this.maxSyncLagNanos = nanos;
        return this;
    }

    @Override
    public long maxSyncRoundTimeNanos() {
        if (maxSyncRoundTimeNanos < 0) {
            maxSyncRoundTimeNanos = defaults.maxSyncRoundTimeNanos();
        }
        if (maxSyncRoundTimeNanos < 0) {
            maxSyncRoundTimeNanos = defaultMaxSyncRoundTimeNanos();
        }
        return maxSyncRoundTimeNanos;
    }

    @Override
    public DurabilityConfigurator maxSyncRoundTime(final long maxSyncRoundTime, final TimeUnit unit) {
        final long nanos = unit.toNanos(maxSyncRoundTime);
        validateMaxSyncRoundTime(nanos);
        this.maxSyncRoundTimeNanos = nanos;
        return this;
    }

    @Override
    public long closeTimeoutNanos() {
        if (closeTimeoutNanos <= 0) {
            closeTimeoutNanos = defaults.closeTimeoutNanos();
        }
        if (closeTimeoutNanos <= 0) {
            closeTimeoutNanos = defaultSyncCloseTimeoutNanos();
        }
        return closeTimeoutNanos;
    }

    @Override
    public DurabilityConfigurator closeTimeout(final long timeout, final TimeUnit unit) {
        final long nanos = unit.toNanos(timeout);
        validateCloseTimeout(nanos);
        this.closeTimeoutNanos = nanos;
        return this;
    }

    @Override
    public RecoveryMode recoveryMode() {
        if (recoveryMode == null) {
            recoveryMode = defaults.recoveryMode();
        }
        if (recoveryMode == null) {
            recoveryMode = defaultRecoveryMode();
        }
        return recoveryMode;
    }

    @Override
    public DurabilityConfigurator recoveryMode(final RecoveryMode recoveryMode) {
        this.recoveryMode = requireNonNull(recoveryMode);
        return this;
    }

    @Override
    public DurabilityConfig toImmutableDurabilityConfig() {
        return new DurabilityConfigImpl(this);
    }

    @Override
    public String toString() {
        return "DurabilityConfiguratorImpl" +
                ":syncInterval=" + (syncIntervalNanos < 0 ? "unset" : formatDurationNanos(syncIntervalNanos)) +
                "|activeWindowSyncInterval=" + (activeWindowSyncIntervalNanos < 0 ? "unset" :
                formatDurationNanos(activeWindowSyncIntervalNanos)) +
                "|syncerRuntimeSupplier=" + syncerRuntimeSupplier +
                "|maxSyncLag=" + (maxSyncLagNanos < 0 ? "unset" : formatDurationNanos(maxSyncLagNanos)) +
                "|maxSyncRoundTime=" + (maxSyncRoundTimeNanos < 0 ? "unset" :
                formatDurationNanos(maxSyncRoundTimeNanos)) +
                "|closeTimeout=" + (closeTimeoutNanos <= 0 ? "unset" : formatDurationNanos(closeTimeoutNanos)) +
                "|recoveryMode=" + (recoveryMode == null ? "unset" : recoveryMode) +
                "|defaults=" + defaults;
    }
}
