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

import org.tools4j.mmap.mapping.api.AsyncRuntime;
import org.tools4j.mmap.mapping.config.AsyncMappingConfig;
import org.tools4j.mmap.mapping.config.MappingConfigurations;
import org.tools4j.mmap.mapping.config.TouchAheadMode;

import java.util.function.Supplier;

import static org.tools4j.mmap.mapping.config.MappingConfigurations.defaultAheadMappingCacheSize;
import static org.tools4j.mmap.mapping.config.MappingConfigurations.defaultMappingCloseTimeoutNanos;
import static org.tools4j.mmap.mapping.config.MappingConfigurations.defaultMappingRuntimeSupplier;
import static org.tools4j.mmap.mapping.config.MappingConfigurations.defaultRegionsToMapAhead;
import static org.tools4j.mmap.mapping.config.MappingConfigurations.defaultTouchAheadMode;

/**
 * Configuration taking values from {@link MappingConfigurations}.
 */
public enum AsyncMappingConfigDefaults implements AsyncMappingConfig {
    ASYNC_MAPPING_CONFIG_DEFAULTS;

    @Override
    public AsyncMappingConfig toImmutableConfig() {
        return new AsyncMappingConfigImpl(this);
    }

    @Override
    public int regionsToMapAhead() {
        return defaultRegionsToMapAhead();
    }

    @Override
    public int aheadMappingCacheSize() {
        return defaultAheadMappingCacheSize();
    }

    @Override
    public TouchAheadMode touchAheadMode() {
        return defaultTouchAheadMode();
    }

    @Override
    public Supplier<? extends AsyncRuntime> mappingRuntimeSupplier() {
        return defaultMappingRuntimeSupplier();
    }

    @Override
    public long closeTimeoutNanos() {
        return defaultMappingCloseTimeoutNanos();
    }

    @Override
    public String toString() {
        return AsyncMappingConfigImpl.toString("AsyncMappingConfigDefaults", this);
    }
}
