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

import org.tools4j.mmap.queue.config.ReaderConfig;
import org.tools4j.mmap.mapping.config.MappingStrategyConfig;

import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultEntryIteratorDurableOnly;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultEntryIteratorHeaderMappingStrategy;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultEntryIteratorPayloadMappingStrategy;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultEntryReaderDurableOnly;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultEntryReaderHeaderMappingStrategy;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultEntryReaderPayloadMappingStrategy;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultMaxOpenEntryIteratorHeaderFiles;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultMaxOpenEntryIteratorPayloadFiles;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultMaxOpenEntryReaderHeaderFiles;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultMaxOpenEntryReaderPayloadFiles;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultMaxOpenPollerHeaderFiles;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultMaxOpenPollerPayloadFiles;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultPollerDurableOnly;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultPollerHeaderMappingStrategy;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultPollerPayloadMappingStrategy;

public enum ReaderConfigDefaults implements ReaderConfig {
    POLLER_CONFIG_DEFAULTS {
        @Override
        public boolean durableOnly() {
            return defaultPollerDurableOnly();
        }

        @Override
        public MappingStrategyConfig headerMappingStrategy() {
            return defaultPollerHeaderMappingStrategy();
        }

        @Override
        public MappingStrategyConfig payloadMappingStrategy() {
            return defaultPollerPayloadMappingStrategy();
        }

        @Override
        public int maxOpenHeaderFiles() {
            return defaultMaxOpenPollerHeaderFiles();
        }

        @Override
        public int maxOpenPayloadFiles() {
            return defaultMaxOpenPollerPayloadFiles();
        }
    },
    ENTRY_READER_CONFIG_DEFAULTS {
        @Override
        public boolean durableOnly() {
            return defaultEntryReaderDurableOnly();
        }

        @Override
        public MappingStrategyConfig headerMappingStrategy() {
            return defaultEntryReaderHeaderMappingStrategy();
        }

        @Override
        public MappingStrategyConfig payloadMappingStrategy() {
            return defaultEntryReaderPayloadMappingStrategy();
        }

        @Override
        public int maxOpenHeaderFiles() {
            return defaultMaxOpenEntryReaderHeaderFiles();
        }

        @Override
        public int maxOpenPayloadFiles() {
            return defaultMaxOpenEntryReaderPayloadFiles();
        }
    },
    ENTRY_ITERATOR_CONFIG_DEFAULTS {
        @Override
        public boolean durableOnly() {
            return defaultEntryIteratorDurableOnly();
        }

        @Override
        public MappingStrategyConfig headerMappingStrategy() {
            return defaultEntryIteratorHeaderMappingStrategy();
        }

        @Override
        public MappingStrategyConfig payloadMappingStrategy() {
            return defaultEntryIteratorPayloadMappingStrategy();
        }

        @Override
        public int maxOpenHeaderFiles() {
            return defaultMaxOpenEntryIteratorHeaderFiles();
        }

        @Override
        public int maxOpenPayloadFiles() {
            return defaultMaxOpenEntryIteratorPayloadFiles();
        }
    };

    @Override
    public ReaderConfig toImmutableReaderConfig() {
        return new ReaderConfigImpl(this);
    }

    @Override
    public String toString() {
        return "ReaderConfigDefaults" +
                ":name=" + name() +
                "|durableOnly=" + durableOnly() +
                "|headerMappingStrategy=" + headerMappingStrategy() +
                "|payloadMappingStrategy=" + payloadMappingStrategy() +
                "|maxOpenHeaderFiles=" + maxOpenHeaderFiles() +
                "|maxOpenPayloadFiles=" + maxOpenPayloadFiles();
    }
}
