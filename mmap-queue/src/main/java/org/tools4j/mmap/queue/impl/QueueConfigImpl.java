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
import org.tools4j.mmap.queue.config.AppenderConfig;
import org.tools4j.mmap.queue.config.ChecksumMode;
import org.tools4j.mmap.queue.config.DurabilityConfig;
import org.tools4j.mmap.queue.config.IndexReaderConfig;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.ReaderConfig;
import org.tools4j.mmap.queue.config.SyncMode;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.queue.impl.QueueConfigDefaults.QUEUE_CONFIG_DEFAULTS;

public class QueueConfigImpl implements QueueConfig {
    private final int maxAppenders;
    private final long minHeaderFileSize;
    private final long maxHeaderFileSize;
    private final long minPayloadFileSize;
    private final long maxPayloadFileSize;
    private final int headerRegionSize;
    private final int payloadRegionSize;
    private final int payloadOverlapSize;
    private final boolean expandHeaderFile;
    private final boolean expandPayloadFiles;
    private final boolean rollHeaderFile;
    private final boolean rollPayloadFiles;
    private final SyncMode syncMode;
    private final ChecksumMode checksumMode;
    private final AppenderConfig appenderConfig;
    private final ReaderConfig pollerConfig;
    private final ReaderConfig entryReaderConfig;
    private final ReaderConfig entryIteratorConfig;
    private final IndexReaderConfig indexReaderConfig;
    private final DurabilityConfig durabilityConfig;
    private final LifecycleListener lifecycleListener;
    private final ErrorListener errorListener;

    public QueueConfigImpl() {
        this(QUEUE_CONFIG_DEFAULTS);
    }

    public QueueConfigImpl(final QueueConfig queueConfig) {
        this(queueConfig.maxAppenders(),
                queueConfig.minHeaderFileSize(),
                queueConfig.maxHeaderFileSize(),
                queueConfig.minPayloadFileSize(),
                queueConfig.maxPayloadFileSize(),
                queueConfig.headerRegionSize(),
                queueConfig.payloadRegionSize(),
                queueConfig.payloadOverlapSize(),
                queueConfig.expandHeaderFile(),
                queueConfig.expandPayloadFiles(),
                queueConfig.rollHeaderFile(),
                queueConfig.rollPayloadFiles(),
                queueConfig.syncMode(),
                queueConfig.checksumMode(),
                queueConfig.appenderConfig(),
                queueConfig.pollerConfig(),
                queueConfig.entryReaderConfig(),
                queueConfig.entryIteratorConfig(),
                queueConfig.indexReaderConfig(),
                queueConfig.durabilityConfig(),
                queueConfig.lifecycleListener(),
                queueConfig.errorListener());
    }

    public QueueConfigImpl(final int maxAppenders,
                           final long minHeaderFileSize,
                           final long maxHeaderFileSize,
                           final long minPayloadFileSize,
                           final long maxPayloadFileSize,
                           final int headerRegionSize,
                           final int payloadRegionSize,
                           final int payloadOverlapSize,
                           final boolean expandHeaderFile,
                           final boolean expandPayloadFiles,
                           final boolean rollHeaderFile,
                           final boolean rollPayloadFiles,
                           final SyncMode syncMode,
                           final ChecksumMode checksumMode,
                           final AppenderConfig appenderConfig,
                           final ReaderConfig pollerConfig,
                           final ReaderConfig entryReaderConfig,
                           final ReaderConfig entryIteratorConfig,
                           final IndexReaderConfig indexReaderConfig,
                           final DurabilityConfig durabilityConfig,
                           final LifecycleListener lifecycleListener,
                           final ErrorListener errorListener) {
        this.maxAppenders = maxAppenders;
        this.minHeaderFileSize = minHeaderFileSize;
        this.maxHeaderFileSize = maxHeaderFileSize;
        this.minPayloadFileSize = minPayloadFileSize;
        this.maxPayloadFileSize = maxPayloadFileSize;
        this.headerRegionSize = headerRegionSize;
        this.payloadRegionSize = payloadRegionSize;
        this.payloadOverlapSize = payloadOverlapSize;
        this.expandHeaderFile = expandHeaderFile;
        this.expandPayloadFiles = expandPayloadFiles;
        this.rollHeaderFile = rollHeaderFile;
        this.rollPayloadFiles = rollPayloadFiles;
        this.syncMode = requireNonNull(syncMode);
        this.checksumMode = requireNonNull(checksumMode);
        this.appenderConfig = appenderConfig.toImmutableAppenderConfig();
        this.pollerConfig = pollerConfig.toImmutableReaderConfig();
        this.entryReaderConfig = entryReaderConfig.toImmutableReaderConfig();
        this.entryIteratorConfig = entryIteratorConfig.toImmutableReaderConfig();
        this.indexReaderConfig = indexReaderConfig.toImmutableIndexReaderConfig();
        this.durabilityConfig = durabilityConfig.toImmutableDurabilityConfig();
        this.lifecycleListener = requireNonNull(lifecycleListener);
        this.errorListener = requireNonNull(errorListener);
    }

    @Override
    public int maxAppenders() {
        return maxAppenders;
    }

    @Override
    public long minHeaderFileSize() {
        return minHeaderFileSize;
    }

    @Override
    public long maxHeaderFileSize() {
        return maxHeaderFileSize;
    }

    @Override
    public long minPayloadFileSize() {
        return minPayloadFileSize;
    }

    @Override
    public long maxPayloadFileSize() {
        return maxPayloadFileSize;
    }

    @Override
    public int headerRegionSize() {
        return headerRegionSize;
    }

    @Override
    public int payloadRegionSize() {
        return payloadRegionSize;
    }

    @Override
    public int payloadOverlapSize() {
        return payloadOverlapSize;
    }

    @Override
    public boolean expandHeaderFile() {
        return expandHeaderFile;
    }

    @Override
    public boolean expandPayloadFiles() {
        return expandPayloadFiles;
    }

    @Override
    public boolean rollHeaderFile() {
        return rollHeaderFile;
    }

    @Override
    public boolean rollPayloadFiles() {
        return rollPayloadFiles;
    }

    @Override
    public SyncMode syncMode() {
        return syncMode;
    }

    @Override
    public ChecksumMode checksumMode() {
        return checksumMode;
    }

    @Override
    public AppenderConfig appenderConfig() {
        return appenderConfig;
    }

    @Override
    public ReaderConfig pollerConfig() {
        return pollerConfig;
    }

    @Override
    public ReaderConfig entryReaderConfig() {
        return entryReaderConfig;
    }

    @Override
    public ReaderConfig entryIteratorConfig() {
        return entryIteratorConfig;
    }

    @Override
    public IndexReaderConfig indexReaderConfig() {
        return indexReaderConfig;
    }

    @Override
    public DurabilityConfig durabilityConfig() {
        return durabilityConfig;
    }

    @Override
    public LifecycleListener lifecycleListener() {
        return lifecycleListener;
    }

    @Override
    public ErrorListener errorListener() {
        return errorListener;
    }

    @Override
    public QueueConfig toImmutableQueueConfig() {
        return this;
    }

    @Override
    public String toString() {
        return "QueueConfigImpl" +
                ":maxAppenders=" + maxAppenders +
                "|minHeaderFileSize=" + minHeaderFileSize +
                "|maxHeaderFileSize=" + maxHeaderFileSize +
                "|minPayloadFileSize=" + minPayloadFileSize +
                "|maxPayloadFileSize=" + maxPayloadFileSize +
                "|headerRegionSize=" + headerRegionSize +
                "|payloadRegionSize=" + payloadRegionSize +
                "|payloadOverlapSize=" + payloadOverlapSize +
                "|expandHeaderFile=" + expandHeaderFile +
                "|expandPayloadFiles=" + expandPayloadFiles +
                "|rollHeaderFile=" + rollHeaderFile +
                "|rollPayloadFiles=" + rollPayloadFiles +
                "|syncMode=" + syncMode +
                "|checksumMode=" + checksumMode +
                "|appenderConfig={" + appenderConfig + "}" +
                "|pollerConfig={" + pollerConfig + "}" +
                "|entryReaderConfig={" + entryReaderConfig + "}" +
                "|entryIteratorConfig={" + entryIteratorConfig + "}" +
                "|indexReaderConfig={" + indexReaderConfig + "}" +
                "|durabilityConfig={" + durabilityConfig + "}" +
                "|lifecycleListener=" + lifecycleListener +
                "|errorListener=" + errorListener;
    }
}
