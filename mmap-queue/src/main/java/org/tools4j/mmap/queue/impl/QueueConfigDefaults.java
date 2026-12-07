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

import org.tools4j.mmap.core.base.ErrorListener;
import org.tools4j.mmap.core.base.LifecycleListener;
import org.tools4j.mmap.core.config.CoreConfigurations;
import org.tools4j.mmap.queue.config.AppenderConfig;
import org.tools4j.mmap.queue.config.ChecksumMode;
import org.tools4j.mmap.queue.config.DurabilityConfig;
import org.tools4j.mmap.queue.config.IndexReaderConfig;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.QueueConfigurations;
import org.tools4j.mmap.queue.config.ReaderConfig;
import org.tools4j.mmap.queue.config.SyncMode;

import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultChecksumMode;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultExpandHeaderFile;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultExpandPayloadFiles;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultHeaderRegionSize;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultMaxAppenders;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultMaxHeaderFileSize;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultMaxPayloadFileSize;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultMinHeaderFileSize;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultMinPayloadFileSize;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultPayloadOverlapSize;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultPayloadRegionSize;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultRollHeaderFile;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultRollPayloadFiles;
import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultSyncMode;
import static org.tools4j.mmap.queue.impl.AppenderConfigDefaults.APPENDER_CONFIG_DEFAULTS;
import static org.tools4j.mmap.queue.impl.DurabilityConfigDefaults.DURABILITY_CONFIG_DEFAULTS;
import static org.tools4j.mmap.queue.impl.IndexReaderConfigDefaults.INDEX_READER_CONFIG_DEFAULTS;
import static org.tools4j.mmap.queue.impl.ReaderConfigDefaults.ENTRY_ITERATOR_CONFIG_DEFAULTS;
import static org.tools4j.mmap.queue.impl.ReaderConfigDefaults.ENTRY_READER_CONFIG_DEFAULTS;
import static org.tools4j.mmap.queue.impl.ReaderConfigDefaults.POLLER_CONFIG_DEFAULTS;

public enum QueueConfigDefaults implements QueueConfig {
    QUEUE_CONFIG_DEFAULTS;

    @Override
    public int maxAppenders() {
        return defaultMaxAppenders();
    }

    @Override
    public long minHeaderFileSize() {
        return defaultMinHeaderFileSize();
    }

    @Override
    public long maxHeaderFileSize() {
        return defaultMaxHeaderFileSize();
    }

    @Override
    public long minPayloadFileSize() {
        return defaultMinPayloadFileSize();
    }

    @Override
    public long maxPayloadFileSize() {
        return defaultMaxPayloadFileSize();
    }

    @Override
    public int headerRegionSize() {
        return defaultHeaderRegionSize();
    }

    @Override
    public int payloadRegionSize() {
        return defaultPayloadRegionSize();
    }

    @Override
    public int payloadOverlapSize() {
        return Math.min(defaultPayloadOverlapSize(), payloadRegionSize());
    }

    @Override
    public boolean expandHeaderFile() {
        return defaultExpandHeaderFile();
    }

    @Override
    public boolean expandPayloadFiles() {
        return defaultExpandPayloadFiles();
    }

    @Override
    public boolean rollHeaderFile() {
        return defaultRollHeaderFile();
    }

    @Override
    public boolean rollPayloadFiles() {
        return defaultRollPayloadFiles();
    }

    @Override
    public SyncMode syncMode() {
        return defaultSyncMode();
    }

    @Override
    public ChecksumMode checksumMode() {
        return defaultChecksumMode();
    }

    @Override
    public AppenderConfig appenderConfig() {
        return APPENDER_CONFIG_DEFAULTS;
    }

    @Override
    public ReaderConfig pollerConfig() {
        return POLLER_CONFIG_DEFAULTS;
    }

    @Override
    public ReaderConfig entryReaderConfig() {
        return ENTRY_READER_CONFIG_DEFAULTS;
    }

    @Override
    public ReaderConfig entryIteratorConfig() {
        return ENTRY_ITERATOR_CONFIG_DEFAULTS;
    }

    @Override
    public IndexReaderConfig indexReaderConfig() {
        return INDEX_READER_CONFIG_DEFAULTS;
    }

    @Override
    public DurabilityConfig durabilityConfig() {
        return DURABILITY_CONFIG_DEFAULTS;
    }

    @Override
    public LifecycleListener lifecycleListener() {
        return QueueConfigurations.defaultLifecycleListener();
    }

    @Override
    public ErrorListener errorListener() {
        return CoreConfigurations.defaultErrorListener();
    }

    @Override
    public QueueConfig toImmutableQueueConfig() {
        return new QueueConfigImpl(this);
    }

    @Override
    public String toString() {
        return "QueueConfigDefaults" +
                ":maxAppenders=" + maxAppenders() +
                "|minHeaderFileSize=" + minHeaderFileSize() +
                "|maxHeaderFileSize=" + maxHeaderFileSize() +
                "|minPayloadFileSize=" + minPayloadFileSize() +
                "|maxPayloadFileSize=" + maxPayloadFileSize() +
                "|headerRegionSize=" + headerRegionSize() +
                "|payloadRegionSize=" + payloadRegionSize() +
                "|payloadOverlapSize=" + payloadOverlapSize() +
                "|expandHeaderFile=" + expandHeaderFile() +
                "|expandPayloadFiles=" + expandPayloadFiles() +
                "|rollHeaderFile=" + rollHeaderFile() +
                "|rollPayloadFiles=" + rollPayloadFiles() +
                "|syncMode=" + syncMode() +
                "|checksumMode=" + checksumMode() +
                "|appenderConfig={" + appenderConfig() + "}" +
                "|pollerConfig={" + pollerConfig() + "}" +
                "|entryReaderConfig={" + entryReaderConfig() + "}" +
                "|entryIteratorConfig={" + entryIteratorConfig() + "}" +
                "|indexReaderConfig={" + indexReaderConfig() + "}" +
                "|durabilityConfig={" + durabilityConfig() + "}" +
                "|lifecycleListener=" + lifecycleListener() +
                "|errorListener=" + errorListener();
    }
}
