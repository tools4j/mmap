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
import org.junit.jupiter.params.provider.ValueSource;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.queue.api.Appender;
import org.tools4j.mmap.queue.api.Move;
import org.tools4j.mmap.queue.api.Poller;
import org.tools4j.mmap.queue.api.Queue;
import org.tools4j.mmap.queue.config.ChecksumMode;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.QueueLayoutConfig;
import org.tools4j.mmap.queue.config.SyncMode;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.tools4j.mmap.mapping.impl.Constants.REGION_SIZE_GRANULARITY;

/**
 * Unit test for {@link QueueMetaFile} and {@link QueueLayoutConfigImpl}: the stored queue layout overrides the
 * configuration of later appenders and readers.
 */
class QueueMetaTest {

    private static final int REGION_SIZE = (int) REGION_SIZE_GRANULARITY;
    private static final int PAYLOAD_OVERLAP_SIZE = 4096;
    private static final int ENTRY_LENGTH = 100;
    private static final int ENTRIES = 5000;

    /** Settings differing from the defaults, with small rolled files so that file indices depend on them */
    private static final QueueConfig CREATOR_CONFIG = QueueConfig.configure()
            .headerRegionSize(REGION_SIZE)
            .payloadRegionSize(REGION_SIZE)
            .payloadOverlapSize(PAYLOAD_OVERLAP_SIZE)
            .minHeaderFileSize(0)
            .maxHeaderFileSize(REGION_SIZE)
            .minPayloadFileSize(0)
            .maxPayloadFileSize(4L * REGION_SIZE)
            .rollHeaderFile(true)
            .rollPayloadFiles(true)
            .checksumMode(ChecksumMode.ON)
            .toImmutableQueueConfig();

    @TempDir
    Path tempDir;

    /** The open modes opening an existing queue without recreating it */
    static Stream<OpenMode> existingQueueOpenModes() {
        return Stream.of(OpenMode.READ_ONLY, OpenMode.READ_ONLY_LAZY, OpenMode.READ_WRITE, OpenMode.OPEN_OR_CREATE);
    }

    @Test
    void metaFileStartsWithMagicAndVersion() throws IOException {
        Queue.open(queueDir(), OpenMode.CREATE).close();
        final ByteBuffer bytes = ByteBuffer.wrap(Files.readAllBytes(metaFile().toPath()))
                .order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(QueueMetaFile.LENGTH, bytes.capacity());
        assertEquals("t4jmmapq", new String(Arrays.copyOf(bytes.array(), 8), StandardCharsets.US_ASCII));
        assertEquals(QueueMetaFile.VERSION, bytes.getInt(8));
        assertEquals(QueueConfig.getDefault().payloadOverlapSize(), bytes.getInt(56));
    }

    @Test
    void metaFileRoundTripsCreatorSettings() {
        Queue.open(queueDir(), OpenMode.CREATE, CREATOR_CONFIG).close();
        assertEquals(layout(CREATOR_CONFIG), QueueMetaFile.read(new QueueFiles(queueDir())));
        assertNull(QueueLayoutConfigs.diff(CREATOR_CONFIG, CREATOR_CONFIG));
    }

    @Test
    void layoutToStringListsAllValues() {
        assertEquals("QueueLayoutConfigImpl:headerRegionSize=" + REGION_SIZE +
                        "|payloadRegionSize=" + REGION_SIZE +
                        "|payloadOverlapSize=" + PAYLOAD_OVERLAP_SIZE +
                        "|minHeaderFileSize=0" +
                        "|maxHeaderFileSize=" + REGION_SIZE +
                        "|minPayloadFileSize=0" +
                        "|maxPayloadFileSize=" + 4L * REGION_SIZE +
                        "|expandHeaderFile=" + CREATOR_CONFIG.expandHeaderFile() +
                        "|expandPayloadFiles=" + CREATOR_CONFIG.expandPayloadFiles() +
                        "|rollHeaderFile=true" +
                        "|rollPayloadFiles=true" +
                        "|syncMode=ON" +
                        "|checksumMode=ON",
                layout(QueueConfig.configure(CREATOR_CONFIG).syncMode(SyncMode.ON)).toString());
    }

    @Test
    void metaSettingsOverrideConfigOfLaterAppendersAndReaders() {
        final File dir = queueDir();
        appendEntries(dir, OpenMode.CREATE, CREATOR_CONFIG, 0, ENTRIES);
        appendEntries(dir, OpenMode.READ_WRITE, QueueConfig.getDefault(), ENTRIES, 2 * ENTRIES);
        try (final Queue queue = Queue.open(dir, OpenMode.READ_ONLY)) {
            assertEquals(expectedEntries(0, 2 * ENTRIES), pollAll(queue.createPoller()));
            assertEquals(2 * ENTRIES, queue.createIndexReader().size());
        }
    }

    @Test
    void maxAppendersLimitsQueueInstanceAndIsNotPartOfLayout() {
        final File dir = queueDir();
        final QueueConfig singleAppenderConfig = QueueConfig.configure().maxAppenders(1).toImmutableQueueConfig();
        try (final Queue single = Queue.open(dir, OpenMode.CREATE, singleAppenderConfig);
             final Queue multi = Queue.open(dir, OpenMode.READ_WRITE)) {
            assertEquals(layout(QueueConfig.getDefault()), QueueMetaFile.read(new QueueFiles(queueDir())));
            single.createAppender();
            assertThrows(IllegalStateException.class, single::createAppender);
            multi.createAppender();
            multi.createAppender();
        }
    }

    @Test
    void queueLayoutIsStoredLayout() {
        final File dir = queueDir();
        Queue.open(dir, OpenMode.CREATE, CREATOR_CONFIG).close();
        for (final OpenMode openMode : List.of(OpenMode.READ_ONLY, OpenMode.READ_WRITE)) {
            try (final Queue queue = Queue.open(dir, openMode, QueueConfig.getDefault())) {
                assertEquals(layout(CREATOR_CONFIG), layout(queue.layout()),
                        openMode.toString());
            }
        }
    }

    @Test
    void lazyQueueHasLayoutOnceCreated() {
        final File dir = queueDir();
        try (final Queue queue = Queue.open(dir, OpenMode.READ_ONLY_LAZY)) {
            assertNull(queue.layout());
            Queue.open(dir, OpenMode.CREATE, CREATOR_CONFIG).close();
            assertEquals(layout(CREATOR_CONFIG), layout(queue.layout()));
        }
    }

    @Test
    void lazyReaderUsesMetaSettingsOfQueueCreatedLater() {
        final File dir = queueDir();
        try (final Queue queue = Queue.open(dir, OpenMode.READ_ONLY_LAZY)) {
            final Poller poller = queue.createPoller();
            assertEquals(List.of(), pollAll(poller));
            assertEquals(0, queue.createIndexReader().size());
            appendEntries(dir, OpenMode.CREATE, CREATOR_CONFIG, 0, ENTRIES);
            assertEquals(expectedEntries(0, ENTRIES), pollAll(poller));
            assertEquals(ENTRIES, queue.createIndexReader().size());
        }
    }

    @Test
    void recreatingQueueRewritesMetaFile() {
        final File dir = queueDir();
        appendEntries(dir, OpenMode.CREATE, CREATOR_CONFIG, 0, 1);
        appendEntries(dir, OpenMode.RECREATE, QueueConfig.getDefault(), 1, 2);
        assertEquals(layout(QueueConfig.getDefault()), QueueMetaFile.read(new QueueFiles(queueDir())));
        final QueueFiles files = new QueueFiles(dir);
        assertTrue(files.openLockFile().isFile(), "open lock file kept");
        assertTrue(files.writerLockFile().isFile(), "writer lock file kept");
        assertTrue(files.readerLockFile().isFile(), "reader lock file kept");
        try (final Queue queue = Queue.open(dir, OpenMode.READ_ONLY)) {
            assertEquals(expectedEntries(1, 2), pollAll(queue.createPoller()));
        }
    }

    @Test
    void incompleteMetaFileIsTreatedAsMissingQueue() throws IOException {
        final File dir = queueDir();
        Queue.open(dir, OpenMode.CREATE, CREATOR_CONFIG).close();
        writeMetaBytes(0, new byte[8]);
        assertNull(QueueMetaFile.read(new QueueFiles(queueDir())));
        assertThrows(IllegalArgumentException.class, () -> Queue.open(dir, OpenMode.READ_ONLY));
        assertThrows(IllegalArgumentException.class, () -> Queue.open(dir, OpenMode.READ_WRITE));
        Queue.open(dir, OpenMode.OPEN_OR_CREATE).close();
        assertEquals(layout(QueueConfig.getDefault()), QueueMetaFile.read(new QueueFiles(queueDir())));
    }

    @ParameterizedTest
    @MethodSource("existingQueueOpenModes")
    void foreignMetaFileIsRejected(final OpenMode openMode) throws IOException {
        Queue.open(queueDir(), OpenMode.CREATE).close();
        writeMetaBytes(0, "t4jmmapx".getBytes(StandardCharsets.US_ASCII));
        assertThrows(IllegalStateException.class, () -> Queue.open(queueDir(), openMode));
    }

    @ParameterizedTest
    @MethodSource("existingQueueOpenModes")
    void unsupportedVersionIsRejected(final OpenMode openMode) throws IOException {
        Queue.open(queueDir(), OpenMode.CREATE).close();
        writeMetaBytes(8, ByteBuffer.allocate(Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0, QueueMetaFile.VERSION + 1).array());
        final IllegalStateException exception = assertThrows(IllegalStateException.class,
                () -> Queue.open(queueDir(), openMode));
        assertNotNull(exception.getMessage());
    }

    @Test
    void version1WithoutPayloadOverlapIsRejected() throws IOException {
        Queue.open(queueDir(), OpenMode.CREATE).close();
        writeMetaBytes(8, ByteBuffer.allocate(Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN).putInt(0, 1).array());
        final IllegalStateException exception = assertThrows(IllegalStateException.class,
                () -> Queue.open(queueDir(), OpenMode.READ_ONLY));
        assertTrue(exception.getMessage().contains("Unsupported queue format version 1"), exception.getMessage());
    }

    @Test
    void unknownFlagIsRejected() throws IOException {
        Queue.open(queueDir(), OpenMode.CREATE).close();
        final int unknownFlag = QueueMetaFile.ALL_FLAGS + 1;
        writeMetaBytes(12, ByteBuffer.allocate(Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN).putInt(0, unknownFlag)
                .array());
        final IllegalStateException exception = assertThrows(IllegalStateException.class,
                () -> Queue.open(queueDir(), OpenMode.READ_ONLY));
        assertTrue(exception.getMessage().contains("Unknown flags 0x" + Integer.toHexString(unknownFlag)),
                exception.getMessage());
    }

    @Test
    void checksumModeAutoIsStoredResolvedAndExistingLayoutWins() {
        final File dir = queueDir();
        Queue.open(dir, OpenMode.CREATE, QueueConfig.configure().checksumMode(ChecksumMode.AUTO)
                .syncMode(SyncMode.ON)).close();
        assertEquals(ChecksumMode.ON, storedLayout().checksumMode(), "AUTO follows the sync mode");
        Queue.open(dir, OpenMode.RECREATE, QueueConfig.configure().checksumMode(ChecksumMode.AUTO)
                .syncMode(SyncMode.OFF)).close();
        assertEquals(ChecksumMode.OFF, storedLayout().checksumMode(), "AUTO follows the sync mode");
        try (final Queue queue = Queue.open(dir, OpenMode.READ_WRITE,
                QueueConfig.configure().checksumMode(ChecksumMode.ON))) {
            assertEquals(ChecksumMode.OFF, queue.layout().checksumMode());
        }
        Queue.open(dir, OpenMode.RECREATE, QueueConfig.configure().checksumMode(ChecksumMode.ON)).close();
        assertEquals(ChecksumMode.ON, storedLayout().checksumMode());
        try (final Queue queue = Queue.open(dir, OpenMode.READ_ONLY,
                QueueConfig.configure().checksumMode(ChecksumMode.OFF))) {
            assertEquals(ChecksumMode.ON, queue.layout().checksumMode());
        }
    }

    @Test
    void syncModeIsStoredResolvedAndExistingLayoutWins() throws IOException {
        final File dir = queueDir();
        Queue.open(dir, OpenMode.CREATE, QueueConfig.configure().syncMode(SyncMode.AUTO)).close();
        final SyncMode resolved = inMemory(dir) ? SyncMode.OFF : SyncMode.ON;
        assertEquals(resolved, storedLayout().syncMode());
        final SyncMode other = resolved == SyncMode.ON ? SyncMode.OFF : SyncMode.ON;
        try (final Queue queue = Queue.open(dir, OpenMode.READ_WRITE, QueueConfig.configure().syncMode(other))) {
            assertEquals(resolved, queue.layout().syncMode());
        }
        Queue.open(dir, OpenMode.RECREATE, QueueConfig.configure().syncMode(other)).close();
        assertEquals(other, storedLayout().syncMode());
    }

    @Test
    void configuredAutoSyncModeMatchesEitherLayout() {
        final QueueLayoutConfig on = layout(QueueConfig.configure(CREATOR_CONFIG).syncMode(SyncMode.ON));
        assertNull(QueueLayoutConfigs.diff(on, QueueConfig.configure(CREATOR_CONFIG).syncMode(SyncMode.AUTO)));
        assertEquals("sync=true (configured false)", String.valueOf(
                QueueLayoutConfigs.diff(on, QueueConfig.configure(CREATOR_CONFIG).syncMode(SyncMode.OFF))));
    }

    @Test
    void configuredAutoChecksumModeMatchesEitherLayout() {
        final QueueLayoutConfig on = layout(CREATOR_CONFIG);
        assertNull(QueueLayoutConfigs.diff(on, QueueConfig.configure(CREATOR_CONFIG).checksumMode(ChecksumMode.AUTO)));
        assertEquals("checksums=true (configured false)", String.valueOf(
                QueueLayoutConfigs.diff(on, QueueConfig.configure(CREATOR_CONFIG).checksumMode(ChecksumMode.OFF))));
    }

    @Test
    void layoutWithUnresolvedChecksumOrSyncModeIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new QueueLayoutConfigImpl(REGION_SIZE, REGION_SIZE,
                PAYLOAD_OVERLAP_SIZE, 0, REGION_SIZE, 0, REGION_SIZE, true, true, true, true, SyncMode.ON, ChecksumMode.AUTO));
        assertThrows(IllegalArgumentException.class, () -> new QueueLayoutConfigImpl(REGION_SIZE, REGION_SIZE,
                PAYLOAD_OVERLAP_SIZE, 0, REGION_SIZE, 0, REGION_SIZE, true, true, true, true, SyncMode.AUTO,
                ChecksumMode.ON));
    }

    @Test
    void invalidPayloadOverlapSizeIsRejected() throws IOException {
        Queue.open(queueDir(), OpenMode.CREATE).close();
        writeMetaBytes(56, new byte[Integer.BYTES]);
        assertThrows(IllegalArgumentException.class, () -> QueueMetaFile.read(new QueueFiles(queueDir())));
    }

    @ParameterizedTest(name = "length={0}")
    @ValueSource(ints = {8, 11, 12, QueueMetaFile.LENGTH - 1})
    void truncatedMetaFileWithMagicIsRejected(final int length) throws IOException {
        Queue.open(queueDir(), OpenMode.CREATE).close();
        try (final RandomAccessFile file = new RandomAccessFile(metaFile(), "rw")) {
            file.setLength(length);
        }
        final IllegalStateException exception = assertThrows(IllegalStateException.class,
                () -> QueueMetaFile.read(new QueueFiles(queueDir())));
        assertTrue(exception.getMessage().contains("Invalid queue meta file of length " + length),
                exception.getMessage());
    }

    @ParameterizedTest
    @MethodSource("existingQueueOpenModes")
    void longerFileWithoutMagicIsRejectedAsForeign(final OpenMode openMode) throws IOException {
        Queue.open(queueDir(), OpenMode.CREATE).close();
        writeMetaBytes(0, new byte[QueueMetaFile.LENGTH + 1]);
        final IllegalStateException exception = assertThrows(IllegalStateException.class,
                () -> Queue.open(queueDir(), openMode));
        assertTrue(exception.getMessage().startsWith("Not a queue meta file"), exception.getMessage());
        assertEquals(QueueMetaFile.LENGTH + 1, metaFile().length(), "foreign file left unchanged");
    }

    @Test
    void longerMetaFileWithMagicIsRejected() throws IOException {
        Queue.open(queueDir(), OpenMode.CREATE).close();
        writeMetaBytes(QueueMetaFile.LENGTH, new byte[1]);
        final IllegalStateException exception = assertThrows(IllegalStateException.class,
                () -> QueueMetaFile.read(new QueueFiles(queueDir())));
        assertTrue(exception.getMessage().contains("Invalid queue meta file of length " + (QueueMetaFile.LENGTH + 1)),
                exception.getMessage());
    }

    @Test
    void allFlagCombinationsRoundTrip() {
        for (int flags = 0; flags <= QueueMetaFile.ALL_FLAGS; flags++) {
            final QueueLayoutConfigImpl layout = new QueueLayoutConfigImpl(REGION_SIZE, 2 * REGION_SIZE,
                    PAYLOAD_OVERLAP_SIZE, REGION_SIZE, 4L * REGION_SIZE, 2L * REGION_SIZE, 8L * REGION_SIZE,
                    (flags & QueueMetaFile.EXPAND_HEADER_FILE_FLAG) != 0,
                    (flags & QueueMetaFile.EXPAND_PAYLOAD_FILES_FLAG) != 0,
                    (flags & QueueMetaFile.ROLL_HEADER_FILE_FLAG) != 0,
                    (flags & QueueMetaFile.ROLL_PAYLOAD_FILES_FLAG) != 0,
                    (flags & QueueMetaFile.SYNC_FLAG) != 0 ? SyncMode.ON : SyncMode.OFF,
                    (flags & QueueMetaFile.CHECKSUMS_FLAG) != 0 ? ChecksumMode.ON : ChecksumMode.OFF);
            final File dir = tempDir.resolve("queue_" + flags).toFile();
            assertTrue(dir.mkdir());
            final QueueFiles files = new QueueFiles(dir);
            try (final QueueOpenLock ignored = QueueOpenLock.lockExclusively(files.openLockFile())) {
                assertEquals(layout, QueueMetaFile.open(files, OpenMode.CREATE, layout));
            }
            assertEquals(layout, QueueMetaFile.read(files), "flags=" + flags);
        }
    }

    @Test
    void creatingQueueCreatesEmptyOpenWriterAndReaderLockFiles() {
        Queue.open(queueDir(), OpenMode.CREATE).close();
        final QueueFiles files = new QueueFiles(queueDir());
        for (final File lockFile : new File[] {files.openLockFile(), files.writerLockFile(), files.readerLockFile()}) {
            assertTrue(lockFile.isFile(), lockFile.getName());
            assertEquals(0, lockFile.length(), lockFile.getName());
        }
    }

    @Test
    void readingNeedsReadAccessToOpenLockFileOnly() {
        final File dir = queueDir();
        appendEntries(dir, OpenMode.CREATE, CREATOR_CONFIG, 0, 2);
        final File openLockFile = new QueueFiles(dir).openLockFile();
        assertTrue(openLockFile.setWritable(false));
        try (final Queue queue = Queue.open(dir, OpenMode.READ_ONLY)) {
            assertEquals(expectedEntries(0, 2), pollAll(queue.createPoller()));
        } finally {
            assertTrue(openLockFile.setWritable(true));
        }
    }

    @Test
    void missingOpenLockFileOfExistingQueueIsRejected() throws IOException {
        final File dir = queueDir();
        Queue.open(dir, OpenMode.CREATE).close();
        Files.delete(new QueueFiles(dir).openLockFile().toPath());
        final IllegalStateException exception = assertThrows(IllegalStateException.class,
                () -> Queue.open(dir, OpenMode.READ_ONLY));
        assertTrue(exception.getMessage().startsWith("Queue open lock file is missing"), exception.getMessage());
    }

    @Test
    void readingMissingMetaFileReturnsNull() {
        assertNull(QueueMetaFile.read(new QueueFiles(tempDir.resolve("missing").toFile())));
    }

    private File queueDir() {
        return tempDir.resolve("queue").toFile();
    }

    private File metaFile() {
        return new QueueFiles(queueDir()).metaFile();
    }

    private QueueLayoutConfig storedLayout() {
        final QueueLayoutConfig layout = QueueMetaFile.read(new QueueFiles(queueDir()));
        assertNotNull(layout);
        return layout;
    }

    private void writeMetaBytes(final long position, final byte[] bytes) throws IOException {
        try (final RandomAccessFile raf = new RandomAccessFile(metaFile(), "rw")) {
            raf.seek(position);
            raf.write(bytes);
        }
    }

    private static void appendEntries(final File dir,
                                      final OpenMode openMode,
                                      final QueueConfig config,
                                      final int from,
                                      final int to) {
        try (final Queue queue = Queue.open(dir, openMode, config)) {
            final Appender appender = queue.createAppender();
            for (int i = from; i < to; i++) {
                appender.append(entry(i).getBytes(StandardCharsets.US_ASCII));
            }
        }
    }

    private static String entry(final int i) {
        return String.format("%0" + ENTRY_LENGTH + "d", i);
    }

    private static List<String> expectedEntries(final int from, final int to) {
        final List<String> entries = new ArrayList<>();
        for (int i = from; i < to; i++) {
            entries.add(entry(i));
        }
        return entries;
    }

    private static List<String> pollAll(final Poller poller) {
        final List<String> entries = new ArrayList<>();
        while (poller.poll((index, buffer, offset, length) -> {
            entries.add(buffer.getTextLatin1(offset, length));
            return Move.NEXT;
        }) > 0) {
            //poll until no more entries
        }
        return entries;
    }

    private static boolean inMemory(final File dir) throws IOException {
        return Set.of("tmpfs", "ramfs", "hugetlbfs").contains(Files.getFileStore(dir.toPath()).type());
    }

    /** Returns the layout a queue created with the given configuration in the temp directory stores */
    private QueueLayoutConfigImpl layout(final QueueLayoutConfig config) {
        return QueueLayoutConfigImpl.of(config, tempDir.toFile());
    }
}
