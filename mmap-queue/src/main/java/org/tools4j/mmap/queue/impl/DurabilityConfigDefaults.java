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

import org.tools4j.mmap.mapping.api.AsyncRuntime;
import org.tools4j.mmap.queue.config.DurabilityConfig;
import org.tools4j.mmap.queue.config.RecoveryMode;

import java.util.function.Supplier;

import static org.tools4j.mmap.core.internal.SystemProperties.formatDurationNanos;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultActiveWindowSyncIntervalNanos;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultMaxSyncLagNanos;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultMaxSyncRoundTimeNanos;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultRecoveryMode;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultSyncCloseTimeoutNanos;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultSyncIntervalNanos;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultSyncerRuntimeSupplier;

public enum DurabilityConfigDefaults implements DurabilityConfig {
    DURABILITY_CONFIG_DEFAULTS;

    @Override
    public long syncIntervalNanos() {
        return defaultSyncIntervalNanos();
    }

    @Override
    public long activeWindowSyncIntervalNanos() {
        return defaultActiveWindowSyncIntervalNanos();
    }

    @Override
    public Supplier<? extends AsyncRuntime> syncerRuntimeSupplier() {
        return defaultSyncerRuntimeSupplier();
    }

    @Override
    public long maxSyncLagNanos() {
        return defaultMaxSyncLagNanos();
    }

    @Override
    public long maxSyncRoundTimeNanos() {
        return defaultMaxSyncRoundTimeNanos();
    }

    @Override
    public long closeTimeoutNanos() {
        return defaultSyncCloseTimeoutNanos();
    }

    @Override
    public RecoveryMode recoveryMode() {
        return defaultRecoveryMode();
    }

    @Override
    public DurabilityConfig toImmutableDurabilityConfig() {
        return new DurabilityConfigImpl(this);
    }

    @Override
    public String toString() {
        return "DurabilityConfigDefaults" +
                ":syncInterval=" + formatDurationNanos(syncIntervalNanos()) +
                "|activeWindowSyncInterval=" + formatDurationNanos(activeWindowSyncIntervalNanos()) +
                "|syncerRuntimeSupplier=" + syncerRuntimeSupplier() +
                "|maxSyncLag=" + formatDurationNanos(maxSyncLagNanos()) +
                "|maxSyncRoundTime=" + formatDurationNanos(maxSyncRoundTimeNanos()) +
                "|closeTimeout=" + formatDurationNanos(closeTimeoutNanos()) +
                "|recoveryMode=" + recoveryMode();
    }
}
