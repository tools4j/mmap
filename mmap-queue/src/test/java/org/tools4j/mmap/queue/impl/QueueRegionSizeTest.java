/*
 * The MIT License (MIT)
 *
 * Copyright (c) 2016-2027 tools4j.org (Marco Terzer, Anton Anufriev)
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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.mapping.config.MappingConfigurations;
import org.tools4j.mmap.queue.api.Appender;
import org.tools4j.mmap.queue.api.AppendingContext;
import org.tools4j.mmap.queue.api.EntryHeader;
import org.tools4j.mmap.queue.api.Queue;
import org.tools4j.mmap.core.base.Describable;
import org.tools4j.mmap.core.base.ErrorListener;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.QueueConfigurations;
import org.tools4j.mmap.queue.config.QueueConfigurator;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.tools4j.mmap.mapping.impl.Constants.REGION_SIZE_GRANULARITY;

/**
 * Unit test for the queue region sizes and payload overlap of {@link QueueConfigurator} and
 * {@link QueueConfiguratorImpl}.
 */
class QueueRegionSizeTest {

    private static final int REGION_SIZE = 4 * (int) REGION_SIZE_GRANULARITY;

    @TempDir
    Path tempDir;

    @Test
    void regionSizesDefaultToMappingDefault() {
        final QueueConfig config = QueueConfig.configure();
        assertEquals(MappingConfigurations.defaultRegionSize(), config.headerRegionSize());
        assertEquals(MappingConfigurations.defaultRegionSize(), config.payloadRegionSize());
        assertEquals(config.headerRegionSize(), config.toImmutableQueueConfig().headerRegionSize());
        assertEquals(config.payloadRegionSize(), config.toImmutableQueueConfig().payloadRegionSize());
    }

    @Test
    void invalidRegionSizesAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> QueueConfig.configure().headerRegionSize(REGION_SIZE + 1));
        assertThrows(IllegalArgumentException.class, () -> QueueConfig.configure().payloadRegionSize(0));
    }

    @Test
    void payloadRegionSizeAndOverlapDefineEntryLengths() {
        final QueueConfig config = QueueConfig.configure()
                .headerRegionSize(REGION_SIZE)
                .payloadRegionSize(REGION_SIZE)
                .payloadOverlap(true);
        assertEquals(REGION_SIZE, config.maxEntryLength());
        try (final Queue queue = Queue.open(tempDir.resolve("queue").toFile(), OpenMode.CREATE, config)) {
            assertEquals(config.maxEntryLength(), queue.layout().maxEntryLength());
            final Appender appender = queue.createAppender();
            try (final AppendingContext context = appender.appending()) {
                assertEquals(config.maxEntryLength(), context.buffer().capacity());
                context.commit(config.maxEntryLength());
            }
            try (final AppendingContext context = appender.appending(config.maxEntryLength())) {
                assertEquals(config.maxEntryLength(), context.buffer().capacity());
                context.commit(config.maxEntryLength());
            }
            assertThrows(IllegalArgumentException.class, () -> appender.appending(config.maxEntryLength() + 1));
            assertEquals(2, queue.createIndexReader().size());
        }
    }

    @Test
    void entryLengthsWithoutPayloadOverlapEndAtTheRegionEnd() {
        final QueueConfig config = QueueConfig.configure().payloadRegionSize(REGION_SIZE).payloadOverlap(false);
        assertEquals(REGION_SIZE - EntryHeader.HEADER_LENGTH, config.maxEntryLength());
    }

    @Test
    void payloadOverlapDefaultsToTrueUnlessTheSystemPropertySaysOtherwise() {
        assertTrue(QueueConfig.configure().payloadOverlap());
        System.setProperty(QueueConfigurations.PAYLOAD_OVERLAP_PROPERTY, "false");
        try {
            final QueueConfig config = QueueConfig.configure();
            assertFalse(config.payloadOverlap());
            try (final Queue queue = Queue.open(tempDir.resolve("queue").toFile(), OpenMode.CREATE, config)) {
                assertFalse(queue.layout().payloadOverlap());
            }
        } finally {
            System.clearProperty(QueueConfigurations.PAYLOAD_OVERLAP_PROPERTY);
        }
    }

    @Test
    void differentPayloadOverlapIsALayoutDifference() {
        final File dir = tempDir.resolve("queue").toFile();
        Queue.open(dir, OpenMode.CREATE, QueueConfig.configure().payloadOverlap(false)).close();
        final List<String> warnings = new ArrayList<>();
        final ErrorListener warningsListener = new ErrorListener() {
            @Override
            public void onWarning(final Describable source, final CharSequence message) {
                warnings.add(message.toString());
            }
        };
        Queue.open(dir, OpenMode.READ_WRITE, QueueConfig.configure().payloadOverlap(false)
                .errorListener(warningsListener)).close();
        assertTrue(warnings.stream().noneMatch(warning -> warning.contains("payloadOverlap")), warnings.toString());
        Queue.open(dir, OpenMode.READ_WRITE, QueueConfig.configure().errorListener(warningsListener)).close();
        assertTrue(warnings.stream().anyMatch(warning -> warning.contains("payloadOverlap=false")),
                warnings.toString());
    }
}
