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

import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultAppenderAppendingCapacity;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultAppenderHeaderFilesToCreateAhead;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultAppenderHeaderMappingStrategy;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultAppenderPayloadFilesToCreateAhead;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultAppenderPayloadMappingStrategy;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultAppenderPrefillHeaderFiles;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultAppenderPrefillPayloadFiles;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultMaxOpenAppenderHeaderFiles;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultMaxOpenAppenderPayloadFiles;

public enum AppenderConfigDefaults implements AppenderConfig {
    APPENDER_CONFIG_DEFAULTS;

    @Override
    public int appendingCapacity() {
        return defaultAppenderAppendingCapacity();
    }

    @Override
    public MappingStrategyConfig headerMappingStrategy() {
        return defaultAppenderHeaderMappingStrategy();
    }

    @Override
    public MappingStrategyConfig payloadMappingStrategy() {
        return defaultAppenderPayloadMappingStrategy();
    }

    @Override
    public AppenderConfig toImmutableAppenderConfig() {
        return new AppenderConfigImpl(this);
    }

    @Override
    public int maxOpenHeaderFiles() {
        return defaultMaxOpenAppenderHeaderFiles();
    }

    @Override
    public int maxOpenPayloadFiles() {
        return defaultMaxOpenAppenderPayloadFiles();
    }

    @Override
    public int headerFilesToCreateAhead() {
        return defaultAppenderHeaderFilesToCreateAhead();
    }

    @Override
    public int payloadFilesToCreateAhead() {
        return defaultAppenderPayloadFilesToCreateAhead();
    }

    @Override
    public boolean prefillHeaderFiles() {
        return defaultAppenderPrefillHeaderFiles();
    }

    @Override
    public boolean prefillPayloadFiles() {
        return defaultAppenderPrefillPayloadFiles();
    }

    @Override
    public String toString() {
        return "AppenderConfigDefaults" +
                ":appendingCapacity=" + appendingCapacity() +
                "|headerMappingStrategy=" + headerMappingStrategy() +
                "|payloadMappingStrategy=" + payloadMappingStrategy() +
                "|maxOpenHeaderFiles=" + maxOpenHeaderFiles() +
                "|maxOpenPayloadFiles=" + maxOpenPayloadFiles() +
                "|headerFilesToCreateAhead=" + headerFilesToCreateAhead() +
                "|payloadFilesToCreateAhead=" + payloadFilesToCreateAhead() +
                "|prefillHeaderFiles=" + prefillHeaderFiles() +
                "|prefillPayloadFiles=" + prefillPayloadFiles();
    }
}
