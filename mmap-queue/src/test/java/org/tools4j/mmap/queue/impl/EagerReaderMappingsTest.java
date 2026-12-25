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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.tools4j.mmap.core.base.ErrorListener;
import org.tools4j.mmap.core.base.LifecycleListener;
import org.tools4j.mmap.mapping.api.DynamicMapping;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.mapping.config.MappingConfigurations;
import org.tools4j.mmap.queue.api.Appender;
import org.tools4j.mmap.queue.api.Queue;
import org.tools4j.mmap.queue.config.IndexReaderConfig;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.QueueConfigurations;
import org.tools4j.mmap.queue.config.ReaderConfig;

import java.io.File;
import java.nio.file.Path;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit test for {@link EagerReaderMappings} created through {@link ReaderMappings} for open modes other than
 * {@link OpenMode#READ_ONLY_LAZY READ_ONLY_LAZY}, or for those while recovery is not pending.
 */
class EagerReaderMappingsTest {

    /** The configuration in effect, with the payload overlap chosen as in a stored layout */
    private static final QueueConfig CONFIG = QueueConfig.configure()
            .payloadOverlapSize(MappingConfigurations.OVERLAP_SIZE_DEFAULT)
            .lifecycleListener(LifecycleListener.NO_OP)
            .errorListener(ErrorListener.NO_OP)
            .toImmutableQueueConfig();

    @TempDir
    Path tempDir;

    private File queueFile() {
        return tempDir.resolve("queue").toFile();
    }

    private ReaderMappings readerMappings(final OpenMode openMode) {
        return ReaderMappings.create(new QueueFiles(queueFile()), openMode, () -> CONFIG, () -> false,
                ReaderConfig.configurePoller());
    }

    static Stream<OpenMode> openModesOtherThanReadOnlyLazy() {
        return Stream.of(OpenMode.READ_ONLY, OpenMode.READ_WRITE, OpenMode.CREATE, OpenMode.OPEN_OR_CREATE,
                OpenMode.RECREATE);
    }

    @ParameterizedTest
    @MethodSource("openModesOtherThanReadOnlyLazy")
    void eagerMappingsAreCreatedForOpenModesOtherThanReadOnlyLazy(final OpenMode openMode) {
        try (final ReaderMappings mappings = readerMappings(openMode)) {
            assertInstanceOf(EagerReaderMappings.class, mappings);
        }
    }

    @Test
    void eagerMappingsRequireQueueToExist() {
        assertThrows(IllegalStateException.class, () -> ReaderMappings.create(new QueueFiles(queueFile()),
                OpenMode.READ_ONLY, () -> null, () -> false, ReaderConfig.configurePoller()));
    }

    @Test
    void lazyMappingsWhileRecoveryIsPending() {
        try (final ReaderMappings mappings = ReaderMappings.create(new QueueFiles(queueFile()), OpenMode.READ_ONLY,
                () -> null, () -> true, ReaderConfig.configurePoller())) {
            assertInstanceOf(LazyReaderMappings.class, mappings);
            assertTrue(mappings.recoveryPending());
            assertNull(mappings.header());
        }
    }

    @Test
    void headerExistsRightAwayAndMovesOnceHeaderFileExists() {
        try (final Queue queue = Queue.open(queueFile(), OpenMode.CREATE, CONFIG);
             final ReaderMappings mappings = readerMappings(OpenMode.READ_ONLY)) {
            final DynamicMapping header = mappings.header();
            assertSame(header, mappings.header());
            assertFalse(header.moveTo(0), "header file does not exist yet");
            try (final Appender ignored = queue.createAppender()) {
                assertTrue(header.moveTo(0));
            }
        }
    }

    @Test
    void payloadMappingIsCreatedOncePerAppender() {
        try (final Queue queue = Queue.open(queueFile(), OpenMode.CREATE, CONFIG);
             final Appender appender0 = queue.createAppender();
             final Appender appender1 = queue.createAppender();
             final ReaderMappings mappings = readerMappings(OpenMode.READ_ONLY)) {
            appender0.append(new byte[8]);
            appender1.append(new byte[8]);
            final DynamicMapping payload = mappings.payload(0);
            assertSame(payload, mappings.payload(0));
            assertNotSame(payload, mappings.payload(1));
        }
    }

    @Test
    void payloadMappingRequiresPayloadFileToExist() {
        try (final ReaderMappings mappings = readerMappings(OpenMode.READ_ONLY)) {
            assertThrows(IllegalArgumentException.class, () -> mappings.payload(0));
        }
    }

    @Test
    void closingClosesHeaderAndPayloadMappings() {
        try (final Queue queue = Queue.open(queueFile(), OpenMode.CREATE, CONFIG);
             final Appender appender = queue.createAppender()) {
            appender.append(new byte[8]);
            final ReaderMappings mappings = readerMappings(OpenMode.READ_ONLY);
            final DynamicMapping header = mappings.header();
            final DynamicMapping payload = mappings.payload(0);
            mappings.close();
            assertTrue(mappings.isClosed());
            assertTrue(header.isClosed());
            assertTrue(payload.isClosed());
            mappings.close();
            assertTrue(mappings.isClosed());
        }
    }

    @Test
    void indexReaderMappingsHaveNoPayload() {
        try (final ReaderMappings mappings = ReaderMappings.create(new QueueFiles(queueFile()), OpenMode.READ_ONLY,
                () -> CONFIG, () -> false, IndexReaderConfig.configure())) {
            assertInstanceOf(EagerReaderMappings.class, mappings);
            assertThrows(UnsupportedOperationException.class, () -> mappings.payload(0));
        }
    }
}
