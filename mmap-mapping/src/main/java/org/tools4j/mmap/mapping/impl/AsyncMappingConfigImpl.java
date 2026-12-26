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
import org.tools4j.mmap.mapping.config.TouchAheadMode;

import java.util.function.Supplier;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.mapping.impl.AsyncMappingConfigDefaults.ASYNC_MAPPING_CONFIG_DEFAULTS;
import static org.tools4j.mmap.core.internal.SystemProperties.formatDurationNanos;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateAheadMappingCacheSize;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateCloseTimeout;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateRegionsToMapAhead;

public record AsyncMappingConfigImpl(int regionsToMapAhead,
                                     int aheadMappingCacheSize,
                                     TouchAheadMode touchAheadMode,
                                     Supplier<? extends AsyncRuntime> mappingRuntimeSupplier,
                                     long closeTimeoutNanos) implements AsyncMappingConfig {
    public AsyncMappingConfigImpl() {
        this(ASYNC_MAPPING_CONFIG_DEFAULTS);
    }

    public AsyncMappingConfigImpl(final AsyncMappingConfig toCopy) {
        this(toCopy.regionsToMapAhead(), toCopy.aheadMappingCacheSize(), toCopy.touchAheadMode(),
                toCopy.mappingRuntimeSupplier(), toCopy.closeTimeoutNanos());
    }

    public AsyncMappingConfigImpl {
        validateRegionsToMapAhead(regionsToMapAhead);
        validateAheadMappingCacheSize(aheadMappingCacheSize);
        requireNonNull(touchAheadMode);
        requireNonNull(mappingRuntimeSupplier);
        validateCloseTimeout(closeTimeoutNanos);
    }

    @Override
    public AsyncMappingConfig toImmutableConfig() {
        return this;
    }

    @Override
    public String toString() {
        return toString("AsyncMappingConfigImpl", this);
    }

    public static String toString(final String name, final AsyncMappingConfig config) {
        return name +
                ":regionsToMapAhead=" + config.regionsToMapAhead() +
                "|aheadMappingCacheSize=" + config.aheadMappingCacheSize() +
                "|touchAheadMode=" + config.touchAheadMode() +
                "|closeTimeout=" + formatDurationNanos(config.closeTimeoutNanos());
    }
}
