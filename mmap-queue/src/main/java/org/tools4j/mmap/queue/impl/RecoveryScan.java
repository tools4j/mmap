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

import org.tools4j.mmap.core.buffer.MemoryBuffer;
import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;
import org.tools4j.mmap.mapping.api.DynamicMapping;
import org.tools4j.mmap.mapping.api.Mappings;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.mapping.config.MappingConfig;
import org.tools4j.mmap.mapping.config.MappingStrategyConfig;
import org.tools4j.mmap.queue.api.Index;
import org.tools4j.mmap.queue.config.ChecksumMode;
import org.tools4j.mmap.queue.config.QueueConfig;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.queue.impl.Headers.HEADER_LENGTH;
import static org.tools4j.mmap.queue.impl.Headers.NULL_HEADER;
import static org.tools4j.mmap.queue.impl.QueueMappingConfigs.headerMappingConfig;
import static org.tools4j.mmap.queue.impl.QueueMappingConfigs.payloadMappingConfig;

/**
 * The scan of a queue for crash recovery: finds the invalid entries from a start index to the end of the header
 * files, as an invalid entry may be followed by valid ones, through read-only mappings with a synchronous mapping
 * strategy, changing nothing. An entry is invalid if its header is missing while a later one is not (a
 * {@link Defect#GAP gap}), if its payload is missing ({@link Defect#MISSING_PAYLOAD}), if its data length is invalid
 * ({@link Defect#INVALID_LENGTH}), or if it fails its checksum ({@link Defect#CHECKSUM}), checked only if the queue
 * has checksums. Without checksums, a torn payload with a valid length cannot be detected.
 * <p>
 * The queue must not be appended to while it is scanned, or appends committing out of order may show as gaps.
 * <p>
 * Allocates the mappings, one per appender ID found, and a buffer for checksums, once per scan, which runs once when
 * a queue is recovered or checked, not on a hot path.
 */
enum RecoveryScan {
    ;

    /** Why an entry is invalid */
    enum Defect {
        /** The header is missing while the header of a later entry is not */
        GAP,
        /** The payload of the entry is missing: its file is missing or ends before it, for instance in a copy */
        MISSING_PAYLOAD,
        /** The data length stored with the entry is invalid, as in a torn payload */
        INVALID_LENGTH,
        /** The checksum stored with the entry differs from the one computed */
        CHECKSUM
    }

    /** Receives the invalid entries in index order */
    @FunctionalInterface
    interface DefectHandler {
        /**
         * Invoked for an invalid entry.
         *
         * @param index  the index of the entry
         * @param defect why the entry is invalid
         */
        void onDefect(long index, Defect defect);
    }

    /**
     * The result of a scan.
     *
     * @param fromIndex        the index the scan started at
     * @param endIndex         the index after the last entry with a header, the start index if there is none
     * @param entries          the number of entries with a header from the start index
     * @param defects          the number of invalid entries, including the indices of gaps
     * @param firstDefectIndex the index of the first invalid entry, {@link Index#NULL} if all are valid
     */
    record Result(long fromIndex, long endIndex, long entries, long defects, long firstDefectIndex) {}

    /**
     * Scans the entries of the queue from the given index to the end of its header files.
     *
     * @param files     the queue files
     * @param config    the queue config with the layout of the queue applied
     * @param fromIndex the index to start at, the one after the durable index, or the first index for a copy
     * @param handler   the handler receiving each invalid entry
     * @return the result of the scan
     * @throws IllegalStateException if mapping fails
     */
    static Result scan(final QueueFiles files,
                       final QueueConfig config,
                       final long fromIndex,
                       final DefectHandler handler) {
        requireNonNull(handler);
        try (final DynamicMapping header = Mappings.dynamicMapping(files.headerFile(), OpenMode.READ_ONLY_LAZY,
                headerMappingConfig(config, MappingStrategyConfig.getDefaultSync(),
                        config.pollerConfig().maxOpenHeaderFiles(), 0, false));
             final Payloads payloads = new Payloads(files, config)) {
            long endIndex = fromIndex;
            long entries = 0;
            long defects = 0;
            long firstDefectIndex = Index.NULL;
            for (long index = fromIndex; index <= Index.MAX; index++) {
                if (!header.moveToExisting(Headers.headerPositionForIndex(index), HEADER_LENGTH)) {
                    break;
                }
                final long hdr = header.buffer().getLongAcquire(0);
                if (hdr == NULL_HEADER) {
                    continue;
                }
                for (long gap = endIndex; gap < index; gap++) {
                    handler.onDefect(gap, Defect.GAP);
                }
                final Defect defect = payloads.check(hdr, index);
                if (defect != null) {
                    handler.onDefect(index, defect);
                }
                if (firstDefectIndex == Index.NULL) {
                    if (index > endIndex) {
                        firstDefectIndex = endIndex;
                    } else if (defect != null) {
                        firstDefectIndex = index;
                    }
                }
                defects += index - endIndex + (defect != null ? 1 : 0);
                endIndex = index + 1;
                entries++;
            }
            return new Result(fromIndex, endIndex, entries, defects, firstDefectIndex);
        }
    }

    /** The payload mappings of a scan, one per appender ID found, created on demand, checking the entries */
    private static final class Payloads implements AutoCloseable {
        private final QueueFiles files;
        private final MappingConfig config;
        private final int maxEntryLength;
        /** The buffer for the index in checksums, null if the queue has no checksums */
        private final MutableMemoryBuffer indexBuffer;
        private final DynamicMapping[] mappings = new DynamicMapping[Headers.MAX_APPENDERS];

        Payloads(final QueueFiles files, final QueueConfig queueConfig) {
            this.files = requireNonNull(files);
            this.config = payloadMappingConfig(queueConfig, MappingStrategyConfig.getDefaultSync(),
                    queueConfig.pollerConfig().maxOpenPayloadFiles(), 0, false);
            this.maxEntryLength = queueConfig.maxEntryLength();
            this.indexBuffer = queueConfig.checksumMode() == ChecksumMode.ON ?
                    MemoryBuffers.allocateDirect(Long.BYTES) : null;
        }

        /** Checks the payload of the entry with the given header, returning the defect, or null if it is valid */
        Defect check(final long hdr, final long index) {
            final MemoryBuffer buffer = moveToPayload(hdr);
            if (buffer == null) {
                return Defect.MISSING_PAYLOAD;
            }
            final int length = EntryHeaderFlyweight.validLength(buffer, maxEntryLength);
            if (length < 0) {
                return Defect.INVALID_LENGTH;
            }
            if (indexBuffer != null && buffer.getInt(EntryHeaderFlyweight.OFFSET_CHECKSUM) != EntryHeaderFlyweight
                    .checksum(EntryHeaderFlyweight.dataChecksum(buffer, length), index, indexBuffer, 0)) {
                return Defect.CHECKSUM;
            }
            return null;
        }

        /** Returns the buffer of the payload at the entry start, or null if the payload does not exist */
        private MemoryBuffer moveToPayload(final long hdr) {
            final int appenderId = Headers.appenderId(hdr);
            DynamicMapping mapping = mappings[appenderId];
            if (mapping == null) {
                mapping = Mappings.dynamicMapping(files.payloadFile(appenderId), OpenMode.READ_ONLY_LAZY, config);
                mappings[appenderId] = mapping;
            }
            return mapping.moveTo(Headers.payloadPosition(hdr), DynamicMapping.STRETCH_LENGTH) ? mapping.buffer() :
                    null;
        }

        @Override
        public void close() {
            for (final DynamicMapping mapping : mappings) {
                if (mapping != null) {
                    mapping.close();
                }
            }
        }
    }
}
