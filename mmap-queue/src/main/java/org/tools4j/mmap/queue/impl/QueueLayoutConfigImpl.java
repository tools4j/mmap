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

import org.tools4j.mmap.core.internal.FileStores;
import org.tools4j.mmap.queue.config.ChecksumMode;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.QueueConfigurations;
import org.tools4j.mmap.queue.config.QueueLayoutConfig;
import org.tools4j.mmap.queue.config.SyncMode;

import java.io.File;
import java.io.UncheckedIOException;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateFileSizes;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateMaxFileSize;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateMinFileSize;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateRegionSize;
import static org.tools4j.mmap.queue.impl.QueueValidations.validatePayloadOverlapSize;

/**
 * Immutable {@link QueueLayoutConfig queue layout}, as stored in the queue's {@link QueueMetaFile meta file}; it
 * overrides the corresponding values of the {@link QueueConfig} used to open an existing queue.
 *
 * @param headerRegionSize   the header region size, defining the increments of expanded header files if the minimum
 *                           header file size is zero
 * @param payloadRegionSize  the payload region size
 * @param payloadOverlapSize the payload overlap size, defining the maximum entry length
 * @param minHeaderFileSize  the minimum header file size, used if the header file is expanded
 * @param maxHeaderFileSize  the maximum header file size, defining the file index if the header file is rolled
 * @param minPayloadFileSize the minimum payload file size, used if payload files are expanded
 * @param maxPayloadFileSize the maximum payload file size, defining the file index if payload files are rolled
 * @param expandHeaderFile   true if the header file is expanded
 * @param expandPayloadFiles true if payload files are expanded
 * @param rollHeaderFile     true if the header file is rolled
 * @param rollPayloadFiles   true if payload files are rolled
 * @param syncMode           {@link SyncMode#ON ON} or {@link SyncMode#OFF OFF}, resolved when the queue was created
 * @param checksumMode       {@link ChecksumMode#ON ON} or {@link ChecksumMode#OFF OFF}, resolved when the queue was
 *                           created
 */
record QueueLayoutConfigImpl(int headerRegionSize,
                             int payloadRegionSize,
                             int payloadOverlapSize,
                             long minHeaderFileSize,
                             long maxHeaderFileSize,
                             long minPayloadFileSize,
                             long maxPayloadFileSize,
                             boolean expandHeaderFile,
                             boolean expandPayloadFiles,
                             boolean rollHeaderFile,
                             boolean rollPayloadFiles,
                             SyncMode syncMode,
                             ChecksumMode checksumMode) implements QueueLayoutConfig {

    QueueLayoutConfigImpl {
        validateRegionSize(headerRegionSize);
        validateRegionSize(payloadRegionSize);
        validatePayloadOverlapSize(payloadRegionSize, payloadOverlapSize);
        validateMinFileSize(minHeaderFileSize);
        validateMaxFileSize(maxHeaderFileSize);
        validateMinFileSize(minPayloadFileSize);
        validateMaxFileSize(maxPayloadFileSize);
        validateFileSizes(minHeaderFileSize, maxHeaderFileSize, expandHeaderFile, headerRegionSize);
        validateFileSizes(minPayloadFileSize, maxPayloadFileSize, expandPayloadFiles, payloadRegionSize);
        if (requireNonNull(syncMode) == SyncMode.AUTO) {
            throw new IllegalArgumentException("Sync mode of a queue layout must be resolved: " + syncMode);
        }
        if (requireNonNull(checksumMode) == ChecksumMode.AUTO) {
            throw new IllegalArgumentException("Checksum mode of a queue layout must be resolved: " + checksumMode);
        }
    }

    /**
     * Returns the layout of a queue created with the given configuration in the given directory, with the sync and
     * checksum modes and the payload overlap size resolved.
     *
     * @param config    the layout configuration of the queue to create
     * @param directory the directory of the queue, an existing directory, whose file system resolves
     *                  {@link SyncMode#AUTO AUTO} and {@link #PAYLOAD_OVERLAP_SIZE_AUTO}, and may limit the layout, as
     *                  {@code hugetlbfs} does
     * @return the layout to store
     * @throws UncheckedIOException if the file system of the directory cannot be determined
     * @throws IllegalArgumentException if the layout is invalid, or not supported on {@code hugetlbfs}
     */
    static QueueLayoutConfigImpl of(final QueueLayoutConfig config, final File directory) {
        final long hugePageSize = FileStores.hugePageSize(directory);
        final int payloadOverlapSize = choosePayloadOverlapSize(config, hugePageSize);
        QueueValidations.validatePayloadOverlapSize(config.payloadRegionSize(), payloadOverlapSize,
                config.payloadOverlapSize() == PAYLOAD_OVERLAP_SIZE_AUTO, directory);
        final SyncMode syncMode = config.syncMode().resolve(directory);
        final QueueLayoutConfigImpl layout = new QueueLayoutConfigImpl(
                config.headerRegionSize(),
                config.payloadRegionSize(),
                payloadOverlapSize,
                config.minHeaderFileSize(),
                config.maxHeaderFileSize(),
                config.minPayloadFileSize(),
                config.maxPayloadFileSize(),
                config.expandHeaderFile(),
                config.expandPayloadFiles(),
                config.rollHeaderFile(),
                config.rollPayloadFiles(),
                syncMode,
                config.checksumMode().resolve(syncMode));
        QueueValidations.validateHugePageLayout(layout, directory, hugePageSize);
        return layout;
    }

    /** Returns the configured payload overlap size, or if AUTO the one chosen for the file system */
    static int choosePayloadOverlapSize(final QueueLayoutConfig config, final long hugePageSize) {
        final int payloadOverlapSize = config.payloadOverlapSize();
        if (payloadOverlapSize != PAYLOAD_OVERLAP_SIZE_AUTO) {
            return payloadOverlapSize;
        }
        return hugePageSize == 0 ? QueueConfigurations.defaultPayloadOverlapSize() : 0;
    }

    /**
     * Returns a copy of the given stored layout with the given checksum mode.
     *
     * @param layout       the layout to copy, with sync and checksum modes resolved
     * @param checksumMode {@link ChecksumMode#ON ON} or {@link ChecksumMode#OFF OFF}
     * @return a layout equal to the given one but for the checksum mode
     */
    static QueueLayoutConfigImpl copyWithChecksumMode(final QueueLayoutConfig layout,
                                                      final ChecksumMode checksumMode) {
        return new QueueLayoutConfigImpl(
                layout.headerRegionSize(),
                layout.payloadRegionSize(),
                layout.payloadOverlapSize(),
                layout.minHeaderFileSize(),
                layout.maxHeaderFileSize(),
                layout.minPayloadFileSize(),
                layout.maxPayloadFileSize(),
                layout.expandHeaderFile(),
                layout.expandPayloadFiles(),
                layout.rollHeaderFile(),
                layout.rollPayloadFiles(),
                layout.syncMode(),
                checksumMode);
    }

    @Override
    public String toString() {
        return "QueueLayoutConfigImpl" +
                ":headerRegionSize=" + headerRegionSize +
                "|payloadRegionSize=" + payloadRegionSize +
                "|payloadOverlapSize=" + payloadOverlapSize +
                "|minHeaderFileSize=" + minHeaderFileSize +
                "|maxHeaderFileSize=" + maxHeaderFileSize +
                "|minPayloadFileSize=" + minPayloadFileSize +
                "|maxPayloadFileSize=" + maxPayloadFileSize +
                "|expandHeaderFile=" + expandHeaderFile +
                "|expandPayloadFiles=" + expandPayloadFiles +
                "|rollHeaderFile=" + rollHeaderFile +
                "|rollPayloadFiles=" + rollPayloadFiles +
                "|syncMode=" + syncMode +
                "|checksumMode=" + checksumMode;
    }
}
