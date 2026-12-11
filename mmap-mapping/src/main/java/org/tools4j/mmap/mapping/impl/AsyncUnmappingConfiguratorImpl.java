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
import org.tools4j.mmap.mapping.config.AsyncUnmappingConfig;
import org.tools4j.mmap.mapping.config.AsyncUnmappingConfigurator;
import org.tools4j.mmap.mapping.config.SharingPolicy;

import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.core.internal.SystemProperties.formatDurationNanos;
import static org.tools4j.mmap.mapping.config.MappingConfigurations.defaultUnmappingCloseTimeoutNanos;
import static org.tools4j.mmap.mapping.config.MappingConfigurations.defaultUnmappingCacheSize;
import static org.tools4j.mmap.mapping.config.MappingConfigurations.defaultUnmappingRuntimeSupplier;
import static org.tools4j.mmap.mapping.impl.AsyncUnmappingConfigDefaults.ASYNC_UNMAPPING_CONFIG_DEFAULTS;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateCloseTimeout;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateUnmappingCacheSize;

public class AsyncUnmappingConfiguratorImpl implements AsyncUnmappingConfigurator {

    private final AsyncUnmappingConfig defaults;
    private int unmappingCacheSize;
    private long closeTimeoutNanos;
    private Supplier<? extends AsyncRuntime> unmappingRuntimeSupplier;

    public AsyncUnmappingConfiguratorImpl() {
        this(ASYNC_UNMAPPING_CONFIG_DEFAULTS);
    }

    public AsyncUnmappingConfiguratorImpl(final AsyncUnmappingConfig defaults) {
        this.defaults = requireNonNull(defaults);
        reset();
    }

    @Override
    public AsyncUnmappingConfigurator reset() {
        unmappingCacheSize = 0;
        unmappingRuntimeSupplier = null;
        closeTimeoutNanos = 0;
        return this;
    }

    @Override
    public int unmappingCacheSize() {
        if (unmappingCacheSize == 0) {
            unmappingCacheSize = defaults.unmappingCacheSize();
        }
        if (unmappingCacheSize == 0) {
            unmappingCacheSize = defaultUnmappingCacheSize();
        }
        return unmappingCacheSize;
    }

    @Override
    public AsyncUnmappingConfigurator unmappingCacheSize(final int cacheSize) {
        if (cacheSize != 0) {
            validateUnmappingCacheSize(cacheSize);
        }
        this.unmappingCacheSize = cacheSize;
        return this;
    }

    @Override
    public Supplier<? extends AsyncRuntime> unmappingRuntimeSupplier() {
        if (unmappingRuntimeSupplier == null) {
            unmappingRuntimeSupplier = defaults.unmappingRuntimeSupplier();
        }
        if (unmappingRuntimeSupplier == null) {
            unmappingRuntimeSupplier = defaultUnmappingRuntimeSupplier();
        }
        return unmappingRuntimeSupplier;
    }

    @Override
    public AsyncUnmappingConfigurator unmappingRuntime(final AsyncRuntime unmappingRuntime) {
        requireNonNull(unmappingRuntime);
        return unmappingRuntimeSupplier(() -> unmappingRuntime);
    }

    @Override
    public AsyncUnmappingConfigurator unmappingRuntime(final SharingPolicy sharingPolicy) {
        return unmappingRuntimeSupplier(AsyncRuntimeInstances.unmappingRuntimeSupplier(sharingPolicy));
    }

    @Override
    public AsyncUnmappingConfigurator unmappingRuntimeSupplier(final Supplier<? extends AsyncRuntime> unmappingRuntimeSupplier) {
        this.unmappingRuntimeSupplier = requireNonNull(unmappingRuntimeSupplier);
        return this;
    }

    @Override
    public AsyncUnmappingConfigurator unmappingRuntimeUsing(final Idler idler) {
        requireNonNull(idler);
        return unmappingRuntimeSupplier(() -> AsyncRuntimeInstances.newUnmappingRuntime(idler));
    }

    @Override
    public AsyncUnmappingConfig toImmutableConfig() {
        return new AsyncUnmappingConfigImpl(this);
    }

    @Override
    public long closeTimeoutNanos() {
        if (closeTimeoutNanos <= 0) {
            closeTimeoutNanos = defaults.closeTimeoutNanos();
        }
        if (closeTimeoutNanos <= 0) {
            closeTimeoutNanos = defaultUnmappingCloseTimeoutNanos();
        }
        return closeTimeoutNanos;
    }

    @Override
    public AsyncUnmappingConfigurator closeTimeout(final long timeout, final TimeUnit unit) {
        final long nanos = unit.toNanos(timeout);
        validateCloseTimeout(nanos);
        this.closeTimeoutNanos = nanos;
        return this;
    }

    @Override
    public String toString() {
        return "AsyncUnmappingConfiguratorImpl" +
                ":unmappingCacheSize=" + unmappingCacheSize +
                "|closeTimeout=" + (closeTimeoutNanos <= 0 ? "unset" : formatDurationNanos(closeTimeoutNanos)) +
                "|defaults=" + defaults;
    }
}
