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

import org.tools4j.mmap.core.idle.Idler;
import org.tools4j.mmap.mapping.api.AsyncRuntime;
import org.tools4j.mmap.mapping.api.AsyncRuntimeInstances;
import org.tools4j.mmap.mapping.config.AsyncMappingConfig;
import org.tools4j.mmap.mapping.config.AsyncMappingConfigurator;
import org.tools4j.mmap.mapping.config.SharingPolicy;
import org.tools4j.mmap.mapping.config.TouchAheadMode;

import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.core.internal.SystemProperties.formatDurationNanos;
import static org.tools4j.mmap.mapping.config.MappingConfigurations.defaultMappingCloseTimeoutNanos;
import static org.tools4j.mmap.mapping.config.MappingConfigurations.defaultAheadMappingCacheSize;
import static org.tools4j.mmap.mapping.config.MappingConfigurations.defaultMappingRuntimeIdler;
import static org.tools4j.mmap.mapping.config.MappingConfigurations.defaultMappingRuntimeSupplier;
import static org.tools4j.mmap.mapping.config.MappingConfigurations.defaultMappingRuntimeThreadFactory;
import static org.tools4j.mmap.mapping.config.MappingConfigurations.defaultRegionsToMapAhead;
import static org.tools4j.mmap.mapping.config.MappingConfigurations.defaultTouchAheadMode;
import static org.tools4j.mmap.mapping.impl.AsyncMappingConfigDefaults.ASYNC_MAPPING_CONFIG_DEFAULTS;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateCloseTimeout;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateAheadMappingCacheSize;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateRegionsToMapAhead;

public class AsyncMappingConfiguratorImpl implements AsyncMappingConfigurator {

    private final AsyncMappingConfig defaults;
    private int regionsToMapAhead;
    private int aheadMappingCacheSize;
    private TouchAheadMode touchAheadMode;
    private Supplier<? extends AsyncRuntime> mappingRuntimeSupplier;
    private long closeTimeoutNanos;
    //set only by mappingRuntimeUsing(..), combined into the runtime supplier, null for the system default
    private Idler newRuntimeIdler;
    private ThreadFactory newRuntimeThreadFactory;

    public AsyncMappingConfiguratorImpl() {
        this(ASYNC_MAPPING_CONFIG_DEFAULTS);
    }

    public AsyncMappingConfiguratorImpl(final AsyncMappingConfig defaults) {
        this.defaults = requireNonNull(defaults);
        reset();
    }

    @Override
    public AsyncMappingConfigurator reset() {
        regionsToMapAhead = 0;
        aheadMappingCacheSize = -1;
        touchAheadMode = null;
        mappingRuntimeSupplier = null;
        closeTimeoutNanos = 0;
        newRuntimeIdler = null;
        newRuntimeThreadFactory = null;
        return this;
    }

    @Override
    public int regionsToMapAhead() {
        if (regionsToMapAhead <= 0) {
            regionsToMapAhead = defaults.regionsToMapAhead();
        }
        if (regionsToMapAhead <= 0) {
            regionsToMapAhead = defaultRegionsToMapAhead();
        }
        return regionsToMapAhead;
    }

    @Override
    public AsyncMappingConfigurator regionsToMapAhead(final int regionsToMapAhead) {
        validateRegionsToMapAhead(regionsToMapAhead);
        this.regionsToMapAhead = regionsToMapAhead;
        return this;
    }

    @Override
    public int aheadMappingCacheSize() {
        if (aheadMappingCacheSize < 0) {
            aheadMappingCacheSize = defaults.aheadMappingCacheSize();
        }
        if (aheadMappingCacheSize < 0) {
            aheadMappingCacheSize = defaultAheadMappingCacheSize();
        }
        return aheadMappingCacheSize;
    }

    @Override
    public AsyncMappingConfigurator aheadMappingCacheSize(final int cacheSize) {
        validateAheadMappingCacheSize(cacheSize);
        this.aheadMappingCacheSize = cacheSize;
        return this;
    }

    @Override
    public TouchAheadMode touchAheadMode() {
        if (touchAheadMode == null) {
            touchAheadMode = defaults.touchAheadMode();
        }
        if (touchAheadMode == null) {
            touchAheadMode = defaultTouchAheadMode();
        }
        return touchAheadMode;
    }

    @Override
    public AsyncMappingConfigurator touchAheadMode(final TouchAheadMode touchAheadMode) {
        this.touchAheadMode = requireNonNull(touchAheadMode);
        return this;
    }

    @Override
    public Supplier<? extends AsyncRuntime> mappingRuntimeSupplier() {
        if (mappingRuntimeSupplier == null) {
            mappingRuntimeSupplier = defaults.mappingRuntimeSupplier();
        }
        if (mappingRuntimeSupplier == null) {
            mappingRuntimeSupplier = defaultMappingRuntimeSupplier();
        }
        return mappingRuntimeSupplier;
    }

    @Override
    public AsyncMappingConfigurator mappingRuntime(final AsyncRuntime mappingRuntime) {
        requireNonNull(mappingRuntime);
        return mappingRuntimeSupplier(() -> mappingRuntime);
    }

    @Override
    public AsyncMappingConfigurator mappingRuntime(final SharingPolicy sharingPolicy) {
        return mappingRuntimeSupplier(AsyncRuntimeInstances.mappingRuntimeSupplier(sharingPolicy));
    }

    @Override
    public AsyncMappingConfigurator mappingRuntimeSupplier(final Supplier<? extends AsyncRuntime> mappingRuntimeSupplier) {
        this.mappingRuntimeSupplier = requireNonNull(mappingRuntimeSupplier);
        newRuntimeIdler = null;
        newRuntimeThreadFactory = null;
        return this;
    }

    @Override
    public AsyncMappingConfigurator mappingRuntimeUsing(final Idler idler) {
        return newRuntimeUsing(requireNonNull(idler), newRuntimeThreadFactory);
    }

    @Override
    public AsyncMappingConfigurator mappingRuntimeUsing(final ThreadFactory threadFactory) {
        return newRuntimeUsing(newRuntimeIdler, requireNonNull(threadFactory));
    }

    private AsyncMappingConfigurator newRuntimeUsing(final Idler idler, final ThreadFactory threadFactory) {
        mappingRuntimeSupplier(() -> AsyncRuntimeInstances.newMappingRuntime(
                idler != null ? idler : defaultMappingRuntimeIdler(), true,
                threadFactory != null ? threadFactory : defaultMappingRuntimeThreadFactory()));
        newRuntimeIdler = idler;
        newRuntimeThreadFactory = threadFactory;
        return this;
    }

    @Override
    public AsyncMappingConfig toImmutableConfig() {
        return new AsyncMappingConfigImpl(this);
    }

    @Override
    public long closeTimeoutNanos() {
        if (closeTimeoutNanos <= 0) {
            closeTimeoutNanos = defaults.closeTimeoutNanos();
        }
        if (closeTimeoutNanos <= 0) {
            closeTimeoutNanos = defaultMappingCloseTimeoutNanos();
        }
        return closeTimeoutNanos;
    }

    @Override
    public AsyncMappingConfigurator closeTimeout(final long timeout, final TimeUnit unit) {
        final long nanos = unit.toNanos(timeout);
        validateCloseTimeout(nanos);
        this.closeTimeoutNanos = nanos;
        return this;
    }

    @Override
    public String toString() {
        return "AsyncMappingConfiguratorImpl" +
                ":regionsToMapAhead=" + regionsToMapAhead +
                "|aheadMappingCacheSize=" + aheadMappingCacheSize +
                "|touchAheadMode=" + (touchAheadMode == null ? "unset" : touchAheadMode) +
                "|closeTimeout=" + (closeTimeoutNanos <= 0 ? "unset" : formatDurationNanos(closeTimeoutNanos)) +
                "|defaults=" + defaults;
    }
}
