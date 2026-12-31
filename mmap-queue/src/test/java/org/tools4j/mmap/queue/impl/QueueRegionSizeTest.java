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
import org.tools4j.mmap.queue.config.QueueLayoutConfig;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.tools4j.mmap.mapping.impl.Constants.REGION_SIZE_GRANULARITY;

/**
 * Unit test for the queue region and payload overlap sizes of {@link QueueConfigurator} and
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
    void payloadRegionAndOverlapSizesDefineEntryLengths() {
        final int payloadOverlapSize = 4096;
        final QueueConfig config = QueueConfig.configure()
                .headerRegionSize(REGION_SIZE)
                .payloadRegionSize(REGION_SIZE)
                .payloadOverlapSize(payloadOverlapSize);
        assertEquals(payloadOverlapSize, config.safeEntryLength());
        assertEquals(REGION_SIZE + payloadOverlapSize - EntryHeader.HEADER_LENGTH, config.maxEntryLength());
        try (final Queue queue = Queue.open(tempDir.resolve("queue").toFile(), OpenMode.CREATE, config)) {
            assertEquals(config.safeEntryLength(), queue.layout().safeEntryLength());
            assertEquals(config.maxEntryLength(), queue.layout().maxEntryLength());
            final Appender appender = queue.createAppender();
            try (final AppendingContext context = appender.appending()) {
                assertEquals(config.safeEntryLength(), context.buffer().capacity());
                context.commit(config.safeEntryLength());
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
    void unsetPayloadOverlapSizeIsChosenByTheFileSystem() {
        final QueueConfig config = QueueConfig.configure();
        assertEquals(QueueLayoutConfig.PAYLOAD_OVERLAP_SIZE_AUTO, config.payloadOverlapSize());
        assertEquals(QueueConfigurations.PAYLOAD_OVERLAP_SIZE_DEFAULT,
                QueueLayoutConfigImpl.choosePayloadOverlapSize(config, 0));
        assertEquals(0, QueueLayoutConfigImpl.choosePayloadOverlapSize(config, 2 << 20), "hugetlbfs");
        assertEquals(4096, QueueLayoutConfigImpl.choosePayloadOverlapSize(
                QueueConfig.configure().payloadOverlapSize(4096), 2 << 20), "set: used as given");
        try (final Queue queue = Queue.open(tempDir.resolve("queue").toFile(), OpenMode.CREATE, config)) {
            assertEquals(QueueConfigurations.PAYLOAD_OVERLAP_SIZE_DEFAULT, queue.layout().payloadOverlapSize());
        }
    }

    @Test
    void systemPropertySetsThePayloadOverlapSizeChosen() {
        System.setProperty(QueueConfigurations.PAYLOAD_OVERLAP_SIZE_PROPERTY, "8192");
        try {
            final QueueConfig config = QueueConfig.configure();
            assertEquals(QueueLayoutConfig.PAYLOAD_OVERLAP_SIZE_AUTO, config.payloadOverlapSize());
            assertEquals(8192, QueueLayoutConfigImpl.choosePayloadOverlapSize(config, 0));
            assertEquals(0, QueueLayoutConfigImpl.choosePayloadOverlapSize(config, 2 << 20), "hugetlbfs");
            try (final Queue queue = Queue.open(tempDir.resolve("queue").toFile(), OpenMode.CREATE, config)) {
                assertEquals(8192, queue.layout().payloadOverlapSize());
            }
        } finally {
            System.clearProperty(QueueConfigurations.PAYLOAD_OVERLAP_SIZE_PROPERTY);
        }
    }

    @Test
    void entryLengthsOfAnUnsetPayloadOverlapSizeCountItAsZero() {
        final QueueConfig config = QueueConfig.configure().payloadRegionSize(REGION_SIZE);
        assertEquals(0, config.safeEntryLength());
        assertEquals(REGION_SIZE - EntryHeader.HEADER_LENGTH, config.maxEntryLength());
    }

    @Test
    void openingFailsWithAPayloadOverlapGreaterThanThePayloadRegionSize() {
        final int smallRegionSize = (int) REGION_SIZE_GRANULARITY;
        assumeTrue(smallRegionSize < QueueConfigurations.PAYLOAD_OVERLAP_SIZE_DEFAULT, "pages smaller than 64 KB");
        final File dir = tempDir.resolve("queue").toFile();
        final QueueConfig unset = QueueConfig.configure().payloadRegionSize(smallRegionSize);
        final QueueConfig set = QueueConfig.configure().payloadRegionSize(smallRegionSize)
                .payloadOverlapSize(2 * smallRegionSize);
        for (final QueueConfig config : List.of(unset, set)) {
            for (final OpenMode openMode : List.of(OpenMode.CREATE, OpenMode.OPEN_OR_CREATE, OpenMode.READ_ONLY_LAZY)) {
                final IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                        () -> Queue.open(dir, openMode, config));
                assertEquals(config == unset, e.getMessage().contains(
                        QueueConfigurations.PAYLOAD_OVERLAP_SIZE_PROPERTY), e.getMessage());
            }
        }
        assertFalse(dir.exists(), "nothing created");

        final File existing = tempDir.resolve("existing").toFile();
        Queue.open(existing, OpenMode.CREATE, QueueConfig.configure()).close();
        assertThrows(IllegalArgumentException.class, () -> Queue.open(existing, OpenMode.READ_ONLY, set),
                "also if the stored layout is used");
    }

    @Test
    void unsetPayloadOverlapSizeIsNoLayoutDifference() {
        final File dir = tempDir.resolve("queue").toFile();
        Queue.open(dir, OpenMode.CREATE, QueueConfig.configure().payloadOverlapSize(8192)).close();
        final List<String> warnings = new ArrayList<>();
        final ErrorListener warningsListener = new ErrorListener() {
            @Override
            public void onWarning(final Describable source, final CharSequence message) {
                warnings.add(message.toString());
            }
        };
        Queue.open(dir, OpenMode.READ_WRITE, QueueConfig.configure().errorListener(warningsListener)).close();
        assertTrue(warnings.stream().noneMatch(warning -> warning.contains("payloadOverlapSize")), warnings.toString());
        Queue.open(dir, OpenMode.READ_WRITE, QueueConfig.configure().payloadOverlapSize(4096)
                .errorListener(warningsListener)).close();
        assertTrue(warnings.stream().anyMatch(warning -> warning.contains("payloadOverlapSize")), warnings.toString());
    }
}
