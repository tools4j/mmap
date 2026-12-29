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

import org.tools4j.mmap.mapping.api.AsyncRuntime;
import org.tools4j.mmap.queue.config.DurabilityConfig;
import org.tools4j.mmap.queue.config.RecoveryMode;

import java.util.function.Supplier;

import static org.tools4j.mmap.core.internal.SystemProperties.formatDurationNanos;
import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateCloseTimeout;
import static org.tools4j.mmap.queue.impl.DurabilityConfigDefaults.DURABILITY_CONFIG_DEFAULTS;
import static org.tools4j.mmap.queue.impl.QueueValidations.validateActiveWindowSyncInterval;
import static org.tools4j.mmap.queue.impl.QueueValidations.validateMaxSyncLag;
import static org.tools4j.mmap.queue.impl.QueueValidations.validateMaxSyncRoundTime;
import static org.tools4j.mmap.queue.impl.QueueValidations.validateSyncInterval;

public record DurabilityConfigImpl(long syncIntervalNanos,
                                   long activeWindowSyncIntervalNanos,
                                   Supplier<? extends AsyncRuntime> syncerRuntimeSupplier,
                                   long maxSyncLagNanos,
                                   long maxSyncRoundTimeNanos,
                                   long closeTimeoutNanos,
                                   RecoveryMode recoveryMode) implements DurabilityConfig {
    public DurabilityConfigImpl() {
        this(DURABILITY_CONFIG_DEFAULTS);
    }

    public DurabilityConfigImpl(final DurabilityConfig config) {
        this(config.syncIntervalNanos(), config.activeWindowSyncIntervalNanos(), config.syncerRuntimeSupplier(),
                config.maxSyncLagNanos(), config.maxSyncRoundTimeNanos(), config.closeTimeoutNanos(),
                config.recoveryMode());
    }

    public DurabilityConfigImpl(final long syncIntervalNanos,
                                final long activeWindowSyncIntervalNanos,
                                final Supplier<? extends AsyncRuntime> syncerRuntimeSupplier,
                                final long maxSyncLagNanos,
                                final long maxSyncRoundTimeNanos,
                                final long closeTimeoutNanos,
                                final RecoveryMode recoveryMode) {
        validateSyncInterval(syncIntervalNanos);
        validateActiveWindowSyncInterval(activeWindowSyncIntervalNanos);
        validateMaxSyncLag(maxSyncLagNanos);
        validateMaxSyncRoundTime(maxSyncRoundTimeNanos);
        validateCloseTimeout(closeTimeoutNanos);
        this.syncIntervalNanos = syncIntervalNanos;
        this.activeWindowSyncIntervalNanos = activeWindowSyncIntervalNanos;
        this.syncerRuntimeSupplier = requireNonNull(syncerRuntimeSupplier);
        this.maxSyncLagNanos = maxSyncLagNanos;
        this.maxSyncRoundTimeNanos = maxSyncRoundTimeNanos;
        this.closeTimeoutNanos = closeTimeoutNanos;
        this.recoveryMode = requireNonNull(recoveryMode);
    }

    @Override
    public DurabilityConfig toImmutableDurabilityConfig() {
        return this;
    }

    @Override
    public String toString() {
        return "DurabilityConfigImpl" +
                ":syncInterval=" + formatDurationNanos(syncIntervalNanos) +
                "|activeWindowSyncInterval=" + formatDurationNanos(activeWindowSyncIntervalNanos) +
                "|syncerRuntimeSupplier=" + syncerRuntimeSupplier +
                "|maxSyncLag=" + formatDurationNanos(maxSyncLagNanos) +
                "|maxSyncRoundTime=" + formatDurationNanos(maxSyncRoundTimeNanos) +
                "|closeTimeout=" + formatDurationNanos(closeTimeoutNanos) +
                "|recoveryMode=" + recoveryMode;
    }
}
