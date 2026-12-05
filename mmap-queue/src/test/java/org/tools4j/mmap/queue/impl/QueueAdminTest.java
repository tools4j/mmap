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
import org.junit.jupiter.params.provider.ValueSource;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.queue.api.Appender;
import org.tools4j.mmap.queue.api.Entry;
import org.tools4j.mmap.queue.api.IterableContext;
import org.tools4j.mmap.queue.api.Queue;
import org.tools4j.mmap.queue.api.QueueAdmin;
import org.tools4j.mmap.queue.config.ChecksumMode;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.QueueLayoutConfig;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.tools4j.mmap.mapping.impl.Constants.REGION_SIZE_GRANULARITY;

/**
 * Unit test for {@link QueueAdmin} and {@link QueueAdminImpl}.
 */
class QueueAdminTest {
    private static final int REGION_SIZE = (int) REGION_SIZE_GRANULARITY;
    /** Enough entries of two appenders to span several header regions and rolled payload files */
    private static final int ENTRIES = 3 * REGION_SIZE / Long.BYTES;

    @TempDir
    Path tempDir;

    @ParameterizedTest(name = "rollPayloadFiles={0}")
    @ValueSource(booleans = {true, false})
    void enablingChecksumsChecksumsAllExistingEntries(final boolean rollPayloadFiles) {
        final File dir = queueDir();
        final List<String> expected = appendEntries(dir, config(ChecksumMode.OFF, rollPayloadFiles));
        try (final QueueAdmin admin = QueueAdmin.open(dir)) {
            assertEquals(ENTRIES, admin.enableChecksums());
            assertEquals(ChecksumMode.ON, admin.layout().checksumMode());
            assertEquals(0, admin.enableChecksums(), "on already");
        }
        try (final Queue queue = Queue.open(dir, OpenMode.READ_WRITE)) {
            assertEquals(ChecksumMode.ON, queue.layout().checksumMode());
            try (final Appender appender = queue.createAppender()) {
                expected.add("appended after enabling");
                appender.append("appended after enabling".getBytes(StandardCharsets.US_ASCII));
            }
            assertEquals(expected, readAll(queue, true));
        }
    }

    @Test
    void appendersOfQueueOpenedBeforeUseTheNewChecksumMode() {
        final File dir = queueDir();
        try (final Queue queue = Queue.open(dir, OpenMode.CREATE, config(ChecksumMode.OFF, true))) {
            try (final QueueAdmin admin = QueueAdmin.open(dir)) {
                admin.enableChecksums();
            }
            try (final Appender appender = queue.createAppender()) {
                appender.append("appended after enabling".getBytes(StandardCharsets.US_ASCII));
            }
            assertEquals(ChecksumMode.OFF, queue.layout().checksumMode(), "layout of the queue opened before");
        }
        try (final Queue queue = Queue.open(dir, OpenMode.READ_ONLY)) {
            assertEquals(List.of("appended after enabling"), readAll(queue, true));
        }
    }

    @Test
    void disablingChecksumsIgnoresStoredChecksums() {
        final File dir = queueDir();
        final List<String> expected = appendEntries(dir, config(ChecksumMode.ON, true));
        try (final QueueAdmin admin = QueueAdmin.open(dir)) {
            admin.disableChecksums();
            assertEquals(ChecksumMode.OFF, admin.layout().checksumMode());
            admin.disableChecksums();
            assertEquals(ChecksumMode.OFF, admin.layout().checksumMode(), "off already");
        }
        try (final Queue queue = Queue.open(dir, OpenMode.READ_WRITE)) {
            assertEquals(ChecksumMode.OFF, queue.layout().checksumMode());
            try (final Appender appender = queue.createAppender()) {
                expected.add("appended after disabling");
                appender.append("appended after disabling".getBytes(StandardCharsets.US_ASCII));
            }
            assertEquals(expected, readAll(queue, false));
        }
    }

    @Test
    void checksumsCanBeEnabledAgainAfterDisabling() {
        final File dir = queueDir();
        final List<String> expected = appendEntries(dir, config(ChecksumMode.ON, true));
        try (final QueueAdmin admin = QueueAdmin.open(dir)) {
            admin.disableChecksums();
        }
        try (final Queue queue = Queue.open(dir, OpenMode.READ_WRITE);
             final Appender appender = queue.createAppender()) {
            expected.add("appended without checksum");
            appender.append("appended without checksum".getBytes(StandardCharsets.US_ASCII));
        }
        try (final QueueAdmin admin = QueueAdmin.open(dir)) {
            assertEquals(ENTRIES + 1, admin.enableChecksums());
        }
        try (final Queue queue = Queue.open(dir, OpenMode.READ_ONLY)) {
            assertEquals(expected, readAll(queue, true));
        }
    }

    @Test
    void enablingChecksumsOfQueueWithoutEntries() {
        final File dir = queueDir();
        Queue.open(dir, OpenMode.CREATE, config(ChecksumMode.OFF, true)).close();
        try (final QueueAdmin admin = QueueAdmin.open(dir)) {
            assertEquals(0, admin.enableChecksums());
        }
        final QueueLayoutConfig layout = QueueMetaFile.read(new QueueFiles(dir).metaFile());
        assertNotNull(layout);
        assertEquals(ChecksumMode.ON, layout.checksumMode());
    }

    @Test
    void openAppenderPreventsOpeningUnlessForced() {
        final File dir = queueDir();
        try (final Queue queue = Queue.open(dir, OpenMode.CREATE, config(ChecksumMode.OFF, true));
             final Appender appender = queue.createAppender()) {
            final IllegalStateException exception = assertThrows(IllegalStateException.class,
                    () -> QueueAdmin.open(dir));
            assertTrue(exception.getMessage().contains("Appender IDs [0] are held"), exception.getMessage());
            //the IDs the failed admin acquired were released, the appender's ID is still held
            assertEquals(1, acquiredIds(dir));
            appender.append(new byte[8]);
            //forced, as if the appender had crashed
            QueueAdmin.open(dir, true).close();
            assertEquals(0, acquiredIds(dir), "all IDs released, also the forced one");
        }
    }

    @Test
    void noAppenderCanBeCreatedWhileOpen() {
        final File dir = queueDir();
        try (final Queue queue = Queue.open(dir, OpenMode.CREATE, config(ChecksumMode.OFF, true))) {
            try (final QueueAdmin admin = QueueAdmin.open(dir)) {
                assertEquals(AppenderIdPool.MAX_IDS, acquiredIds(dir));
                assertThrows(IllegalStateException.class, queue::createAppender);
                assertEquals(ChecksumMode.OFF, admin.layout().checksumMode());
            }
            queue.createAppender().close();
        }
    }

    @Test
    void entryWithInvalidLengthIsRejected() throws IOException {
        final File dir = queueDir();
        appendEntries(dir, config(ChecksumMode.OFF, false));
        try (final RandomAccessFile payload = new RandomAccessFile(new QueueFiles(dir).payloadFile(0), "rw")) {
            payload.writeInt(-1);
        }
        try (final QueueAdmin admin = QueueAdmin.open(dir)) {
            final IllegalStateException exception = assertThrows(IllegalStateException.class,
                    admin::enableChecksums);
            assertTrue(exception.getMessage().contains("of entry 0"), exception.getMessage());
            assertEquals(ChecksumMode.OFF, admin.layout().checksumMode(), "flag set only after all entries");
        }
    }

    @Test
    void missingQueueIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> QueueAdmin.open(queueDir()));
    }

    @Test
    void closedAdminRejectsChanges() {
        final File dir = queueDir();
        Queue.open(dir, OpenMode.CREATE).close();
        final QueueAdmin admin = QueueAdmin.open(dir);
        admin.close();
        assertTrue(admin.isClosed());
        assertThrows(IllegalStateException.class, admin::enableChecksums);
        assertThrows(IllegalStateException.class, admin::disableChecksums);
        assertEquals(0, acquiredIds(dir));
    }

    private File queueDir() {
        return tempDir.resolve("queue").toFile();
    }

    private static QueueConfig config(final ChecksumMode checksumMode, final boolean rollPayloadFiles) {
        return QueueConfig.configure()
                .headerRegionSize(REGION_SIZE)
                .payloadRegionSize(REGION_SIZE)
                .payloadOverlapSize(4096)
                .minHeaderFileSize(0)
                .maxHeaderFileSize(16L * REGION_SIZE)
                .minPayloadFileSize(0)
                .maxPayloadFileSize(rollPayloadFiles ? 2L * REGION_SIZE : 256L * REGION_SIZE)
                .rollPayloadFiles(rollPayloadFiles)
                .checksumMode(checksumMode)
                .toImmutableQueueConfig();
    }

    /** Creates the queue and appends entries of two appenders in turn, returning the entries */
    private static List<String> appendEntries(final File dir, final QueueConfig config) {
        final List<String> entries = new ArrayList<>();
        try (final Queue queue = Queue.open(dir, OpenMode.CREATE, config);
             final Appender appender0 = queue.createAppender();
             final Appender appender1 = queue.createAppender()) {
            for (int i = 0; i < ENTRIES; i++) {
                final String entry = "entry " + i + (i % 3 == 0 ? "" : " with a few more bytes");
                entries.add(entry);
                assertEquals(i, (i % 2 == 0 ? appender0 : appender1)
                        .append(entry.getBytes(StandardCharsets.US_ASCII)));
            }
        }
        return entries;
    }

    /** Reads all entries, checking their stored and computed checksums */
    private static List<String> readAll(final Queue queue, final boolean checksums) {
        final List<String> entries = new ArrayList<>();
        try (final IterableContext context = queue.createEntryIterator().readingFromFirst()) {
            for (final Entry entry : context) {
                final String index = "index " + entry.index();
                assertEquals(entry.storedChecksum(), entry.computeChecksum(), index);
                if (checksums) {
                    assertNotEquals(0, entry.storedChecksum(), index);
                } else {
                    assertEquals(0, entry.storedChecksum(), index);
                }
                entries.add(entry.buffer().getTextLatin1(0, entry.buffer().capacity()));
            }
        }
        return entries;
    }

    private static int acquiredIds(final File dir) {
        try (final AppenderIdPool pool = new AppenderIdPool(new QueueFiles(dir).idPoolFile())) {
            return pool.acquired();
        }
    }
}
