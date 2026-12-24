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

import org.tools4j.mmap.queue.config.AppenderConfig;
import org.tools4j.mmap.mapping.config.MappingStrategyConfig;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.queue.impl.AppenderConfigDefaults.APPENDER_CONFIG_DEFAULTS;

public record AppenderConfigImpl(int appendingCapacity,
                                 MappingStrategyConfig headerMappingStrategy,
                                 MappingStrategyConfig payloadMappingStrategy,
                                 int maxOpenHeaderFiles,
                                 int maxOpenPayloadFiles,
                                 int headerFilesToCreateAhead,
                                 int payloadFilesToCreateAhead,
                                 boolean prefillHeaderFiles,
                                 boolean prefillPayloadFiles) implements AppenderConfig {
    public AppenderConfigImpl() {
        this(APPENDER_CONFIG_DEFAULTS);
    }

    public AppenderConfigImpl(final AppenderConfig config) {
        this(config.appendingCapacity(), config.headerMappingStrategy(), config.payloadMappingStrategy(),
                config.maxOpenHeaderFiles(), config.maxOpenPayloadFiles(), config.headerFilesToCreateAhead(),
                config.payloadFilesToCreateAhead(), config.prefillHeaderFiles(), config.prefillPayloadFiles());
    }

    public AppenderConfigImpl(final int appendingCapacity,
                              final MappingStrategyConfig headerMappingStrategy,
                              final MappingStrategyConfig payloadMappingStrategy,
                              final int maxOpenHeaderFiles,
                              final int maxOpenPayloadFiles,
                              final int headerFilesToCreateAhead,
                              final int payloadFilesToCreateAhead,
                              final boolean prefillHeaderFiles,
                              final boolean prefillPayloadFiles) {
        this.appendingCapacity = appendingCapacity;
        this.headerMappingStrategy = requireNonNull(headerMappingStrategy);
        this.payloadMappingStrategy = requireNonNull(payloadMappingStrategy);
        this.maxOpenHeaderFiles = maxOpenHeaderFiles;
        this.maxOpenPayloadFiles = maxOpenPayloadFiles;
        this.headerFilesToCreateAhead = headerFilesToCreateAhead;
        this.payloadFilesToCreateAhead = payloadFilesToCreateAhead;
        this.prefillHeaderFiles = prefillHeaderFiles;
        this.prefillPayloadFiles = prefillPayloadFiles;
    }

    @Override
    public AppenderConfig toImmutableAppenderConfig() {
        return this;
    }

    @Override
    public String toString() {
        return "AppenderConfigImpl" +
                ":appendingCapacity=" + appendingCapacity +
                "|headerMappingStrategy=" + headerMappingStrategy +
                "|payloadMappingStrategy=" + payloadMappingStrategy +
                "|maxOpenHeaderFiles=" + maxOpenHeaderFiles +
                "|maxOpenPayloadFiles=" + maxOpenPayloadFiles +
                "|headerFilesToCreateAhead=" + headerFilesToCreateAhead +
                "|payloadFilesToCreateAhead=" + payloadFilesToCreateAhead +
                "|prefillHeaderFiles=" + prefillHeaderFiles +
                "|prefillPayloadFiles=" + prefillPayloadFiles;
    }
}
