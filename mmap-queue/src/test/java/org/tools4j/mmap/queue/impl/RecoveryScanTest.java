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
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.mapping.impl.RollingFiles;
import org.tools4j.mmap.queue.admin.EntryFinding;
import org.tools4j.mmap.queue.api.Appender;
import org.tools4j.mmap.queue.api.EntryHeader;
import org.tools4j.mmap.queue.api.Index;
import org.tools4j.mmap.queue.api.Queue;
import org.tools4j.mmap.queue.config.ChecksumMode;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.impl.RecoveryScan.Result;
import org.tools4j.mmap.queue.impl.RecoveryScan.ScanControl;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.tools4j.mmap.mapping.impl.Constants.REGION_SIZE_GRANULARITY;

/**
 * Unit test for {@link RecoveryScan}.
 */
class RecoveryScanTest {

    private static final int REGION_SIZE = (int) REGION_SIZE_GRANULARITY;
    /** Three header regions of entries, in three header files if rolled */
    private static final int ENTRIES = 3 * REGION_SIZE / Long.BYTES;

    @TempDir
    Path tempDir;

    @ParameterizedTest(name = "checksumMode={0}, rollHeaderFile={1}")
    @CsvSource({"ON,true", "ON,false", "OFF,true", "OFF,false"})
    void validEntriesHaveNoDefects(final ChecksumMode checksumMode, final boolean rollHeaderFile) {
        final File dir = appendEntries(config(checksumMode, rollHeaderFile));
        assertEquals(new Result(0, ENTRIES, ENTRIES, 0, Index.NULL), scan(dir, 0, RecoveryScanTest::noDefect));
        assertEquals(new Result(10, ENTRIES, ENTRIES - 10, 0, Index.NULL), scan(dir, 10, RecoveryScanTest::noDefect));
        assertEquals(new Result(ENTRIES, ENTRIES, 0, 0, Index.NULL), scan(dir, ENTRIES, RecoveryScanTest::noDefect));
    }

    @ParameterizedTest(name = "rollHeaderFile={0}")
    @ValueSource(booleans = {true, false})
    void gapsAreMissingHeadersBeforeTheLastOneUpToTheEndOfTheHeaderFiles(final boolean rollHeaderFile)
            throws IOException {
        final QueueConfig config = config(ChecksumMode.ON, rollHeaderFile);
        final File dir = appendEntries(config);
        final long inLastRegion = 2L * REGION_SIZE / Long.BYTES + 3;
        for (final long index : new long[] {5, 6, inLastRegion, ENTRIES - 1}) {
            clearHeader(dir, config, index);
        }
        final List<String> defects = new ArrayList<>();
        assertEquals(new Result(0, ENTRIES - 1, ENTRIES - 4, 3, 5), scan(dir, 0, collect(defects)),
                "the last header missing is no gap");
        assertEquals(List.of("5:GAP", "6:GAP", inLastRegion + ":GAP"), defects);

        defects.clear();
        assertEquals(new Result(6, ENTRIES - 1, ENTRIES - 9, 2, 6), scan(dir, 6, collect(defects)));
        assertEquals(List.of("6:GAP", inLastRegion + ":GAP"), defects, "none before the start index");
    }

    @Test
    void handlerEndsCheckingOrAbortsTheScan() throws IOException {
        final QueueConfig config = config(ChecksumMode.ON, false);
        final File dir = appendEntries(config);
        clearHeader(dir, config, 5);
        clearHeader(dir, config, 6);
        final List<Long> passed = new ArrayList<>();
        assertEquals(new Result(0, ENTRIES, 5, 1, 5), scanFromFirst(dir, (index, header, defect, payload) -> {
            passed.add(index);
            return index == 5 ? ScanControl.FIND_END : ScanControl.CHECK;
        }), "end found without checking after the first gap");
        assertEquals(List.of(0L, 1L, 2L, 3L, 4L, 5L), passed);

        passed.clear();
        assertEquals(new Result(0, 3, 3, 0, Index.NULL), scanFromFirst(dir, (index, header, defect, payload) -> {
            passed.add(index);
            return index == 2 ? ScanControl.ABORT : ScanControl.CHECK;
        }), "incomplete");
        assertEquals(List.of(0L, 1L, 2L), passed);
    }

    @ParameterizedTest(name = "checksumMode={0}")
    @ValueSource(strings = {"ON", "OFF"})
    void corruptDataFailsChecksumAndCorruptLengthIsInvalid(final ChecksumMode checksumMode) throws IOException {
        final QueueConfig config = config(checksumMode, false);
        final File dir = appendEntries(config);
        //appender 0 appended the even entries
        try (final RandomAccessFile payload = new RandomAccessFile(new QueueFiles(dir).payloadFile(0), "rw")) {
            payload.seek(payloadPosition(dir, config, 4) + EntryHeader.HEADER_LENGTH + 3);
            payload.write('X');
            payload.seek(payloadPosition(dir, config, 8));
            payload.writeInt(-1);
        }
        final List<String> defects = new ArrayList<>();
        final Result result = scan(dir, 0, collect(defects));
        if (checksumMode == ChecksumMode.ON) {
            assertEquals(List.of("4:CHECKSUM", "8:INVALID_LENGTH"), defects);
            assertEquals(new Result(0, ENTRIES, ENTRIES, 2, 4), result);
        } else {
            assertEquals(List.of("8:INVALID_LENGTH"), defects, "torn data undetected without checksums");
            assertEquals(new Result(0, ENTRIES, ENTRIES, 1, 8), result);
        }
    }

    @Test
    void entriesOfMissingPayloadFileHaveMissingPayload() throws IOException {
        final File dir = appendEntries(config(ChecksumMode.ON, false));
        Files.delete(new QueueFiles(dir).payloadFile(1).toPath());
        final List<String> defects = new ArrayList<>();
        assertEquals(new Result(0, ENTRIES, ENTRIES, ENTRIES / 2, 1), scan(dir, 0, collect(defects)));
        for (int i = 0; i < ENTRIES / 2; i++) {
            assertEquals((2 * i + 1) + ":MISSING_PAYLOAD", defects.get(i));
        }
    }

    @Test
    void queueWithoutHeaderFileHasNoEntries() {
        final File dir = tempDir.resolve("queue").toFile();
        Queue.open(dir, OpenMode.CREATE, config(ChecksumMode.ON, true)).close();
        assertTrue(new QueueFiles(dir).metaFile().isFile());
        assertEquals(new Result(0, 0, 0, 0, Index.NULL), scan(dir, 0, RecoveryScanTest::noDefect));
    }

    private static Result scan(final File dir, final long fromIndex, final RecoveryScan.DefectHandler handler) {
        final QueueFiles files = new QueueFiles(dir);
        return RecoveryScan.scan(files, QueueLayoutConfigs.applyLayout(QueueConfig.getDefault(),
                QueueMetaFile.readLayout(files)), fromIndex, handler);
    }

    private static Result scanFromFirst(final File dir, final RecoveryScan.ScanHandler handler) {
        final QueueFiles files = new QueueFiles(dir);
        return RecoveryScan.scan(files, QueueLayoutConfigs.applyLayout(QueueConfig.getDefault(),
                QueueMetaFile.readLayout(files)), Index.FIRST, handler);
    }

    private static void noDefect(final long index, final EntryFinding defect) {
        fail("defect " + defect + " of entry " + index);
    }

    private static RecoveryScan.DefectHandler collect(final List<String> defects) {
        return (index, defect) -> defects.add(index + ":" + defect);
    }

    private static QueueConfig config(final ChecksumMode checksumMode, final boolean rollHeaderFile) {
        return QueueConfig.configure()
                .headerRegionSize(REGION_SIZE)
                .payloadRegionSize(REGION_SIZE)
                .payloadOverlapSize(4096)
                .minHeaderFileSize(0)
                .maxHeaderFileSize(rollHeaderFile ? REGION_SIZE : 16L * REGION_SIZE)
                .rollHeaderFile(rollHeaderFile)
                .minPayloadFileSize(0)
                .maxPayloadFileSize(256L * REGION_SIZE)
                .rollPayloadFiles(false)
                .checksumMode(checksumMode)
                .toImmutableQueueConfig();
    }

    /** Creates the queue and appends entries of two appenders in turn */
    private File appendEntries(final QueueConfig config) {
        final File dir = tempDir.resolve("queue").toFile();
        try (final Queue queue = Queue.open(dir, OpenMode.CREATE, config);
             final Appender appender0 = queue.createAppender();
             final Appender appender1 = queue.createAppender()) {
            for (int i = 0; i < ENTRIES; i++) {
                final String entry = "entry " + i + (i % 3 == 0 ? "" : " with a few more bytes");
                assertEquals(i, (i % 2 == 0 ? appender0 : appender1)
                        .append(entry.getBytes(StandardCharsets.US_ASCII)));
            }
        }
        return dir;
    }

    /** Clears the header of the entry in the header file, as a lost page would */
    static void clearHeader(final File dir, final QueueConfig config, final long index) throws IOException {
        try (final RandomAccessFile header = headerFile(dir, config, index)) {
            header.writeLong(Headers.NULL_HEADER);
        }
    }

    private static long payloadPosition(final File dir, final QueueConfig config, final long index)
            throws IOException {
        return Headers.payloadPosition(header(dir, config, index));
    }

    private static long header(final File dir, final QueueConfig config, final long index) throws IOException {
        try (final RandomAccessFile header = headerFile(dir, config, index)) {
            return Long.reverseBytes(header.readLong());
        }
    }

    /** Changes a byte of the data of the entry, as a torn payload would, in a queue whose payload files are not rolled */
    static void corruptData(final File dir, final QueueConfig config, final long index) throws IOException {
        final long header = header(dir, config, index);
        try (final RandomAccessFile payload = new RandomAccessFile(
                new QueueFiles(dir).payloadFile(Headers.appenderId(header)), "rw")) {
            payload.seek(Headers.payloadPosition(header) + EntryHeader.HEADER_LENGTH);
            final int data = payload.read();
            payload.seek(Headers.payloadPosition(header) + EntryHeader.HEADER_LENGTH);
            payload.write(data ^ 0xff);
        }
    }

    /** Opens the header file holding the header of the entry, positioned at it */
    private static RandomAccessFile headerFile(final File dir, final QueueConfig config, final long index)
            throws IOException {
        final long position = Headers.headerPositionForIndex(index);
        final File headerFile = new QueueFiles(dir).headerFile();
        final long maxFileSize = config.maxHeaderFileSize();
        final RandomAccessFile file = new RandomAccessFile(config.rollHeaderFile() ?
                RollingFiles.fileForIndex(headerFile, (int) (position / maxFileSize)) : headerFile, "rw");
        file.seek(config.rollHeaderFile() ? position % maxFileSize : position);
        return file;
    }
}
