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
package org.tools4j.mmap.queue.tool;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.queue.admin.QueueAdmin;
import org.tools4j.mmap.queue.api.Appender;
import org.tools4j.mmap.queue.api.Queue;
import org.tools4j.mmap.queue.config.ChecksumMode;
import org.tools4j.mmap.queue.config.QueueConfig;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit test for {@link QueueAdminTool}.
 */
class QueueAdminToolTest {
    private static final int ENTRIES = 150;

    @TempDir
    Path tempDir;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    @Test
    void printsUsageWithoutArgumentsOrWithHelp() {
        assertEquals(QueueAdminTool.OK, run());
        assertEquals(QueueAdminTool.USAGE, out());
        out.reset();
        assertEquals(QueueAdminTool.OK, run("some-dir", "--help"));
        assertEquals(QueueAdminTool.USAGE, out());
    }

    @Test
    void rejectsInvalidArguments() {
        assertEquals(QueueAdminTool.ERROR, run(queueDir().getPath()));
        assertTrue(err().startsWith("Invalid arguments"), err());
        err.reset();
        assertEquals(QueueAdminTool.ERROR, run(queueDir().getPath(), "info", "--verbose"));
        assertTrue(err().startsWith("Invalid arguments"), err());
        err.reset();
        assertEquals(QueueAdminTool.ERROR, run(queueDir().getPath(), "frobnicate"));
        assertTrue(err().startsWith("Unknown command: frobnicate"), err());
    }

    @Test
    void reportsErrorForMissingQueue() {
        assertEquals(QueueAdminTool.ERROR, run(queueDir().getPath(), "enable-checksums"));
        assertTrue(err().startsWith("Error: Queue does not exist"), err());
    }

    @Test
    void printsInfo() {
        createQueue(ChecksumMode.OFF);
        assertEquals(QueueAdminTool.OK, run(queueDir().getPath(), "info"));
        assertTrue(out().contains("entries            : " + ENTRIES), out());
        assertTrue(out().contains("checksums          : OFF"), out());
        assertTrue(out().matches("(?s).*sync               : (ON|OFF).*"), out());
    }

    @Test
    void enablesValidatesAndDisablesChecksums() {
        createQueue(ChecksumMode.OFF);
        final String dir = queueDir().getPath();
        assertEquals(QueueAdminTool.ERROR, run(dir, "validate-checksums"));
        assertTrue(err().startsWith("Error: Checksums are off"), err());

        assertEquals(QueueAdminTool.OK, run(dir, "enable-checksums"));
        assertEquals("Checksums enabled, " + ENTRIES + " entries checksummed" + System.lineSeparator(), out());
        out.reset();
        assertEquals(QueueAdminTool.OK, run(dir, "enable-checksums"));
        assertEquals("Checksums are on already" + System.lineSeparator(), out());
        out.reset();
        assertEquals(QueueAdminTool.OK, run(dir, "validate-checksums"));
        assertEquals(ENTRIES + " entries validated, 0 invalid" + System.lineSeparator(), out());
        out.reset();
        assertEquals(QueueAdminTool.OK, run(dir, "disable-checksums"));
        assertEquals("Checksums disabled" + System.lineSeparator(), out());
        out.reset();
        assertEquals(QueueAdminTool.OK, run(dir, "disable-checksums"));
        assertEquals("Checksums are off already" + System.lineSeparator(), out());
    }

    @Test
    void listsInvalidEntriesUpToMax() throws IOException {
        createQueue(ChecksumMode.ON);
        //zero the data of every entry, each 8 bytes of header and 8 bytes of data
        try (final RandomAccessFile payload = new RandomAccessFile(new File(queueDir(), "queue_data_0.mmq"), "rw")) {
            for (int i = 0; i < ENTRIES; i++) {
                payload.seek(16L * i + 8);
                payload.writeLong(0);
            }
        }
        assertEquals(QueueAdminTool.INVALID_ENTRIES, run(queueDir().getPath(), "validate-checksums"));
        final String[] lines = out().split(System.lineSeparator());
        assertEquals(QueueAdminTool.MAX_LISTED_INVALID_ENTRIES + 2, lines.length, out());
        assertEquals("invalid entry: 0", lines[0]);
        assertEquals("... " + (ENTRIES - QueueAdminTool.MAX_LISTED_INVALID_ENTRIES) + " more invalid entries",
                lines[lines.length - 2]);
        assertEquals(ENTRIES + " entries validated, " + ENTRIES + " invalid", lines[lines.length - 1]);
    }

    @Test
    void reportsEntriesWithCorruptDataOrLength() throws IOException {
        createQueue(ChecksumMode.ON);
        try (final RandomAccessFile payload = new RandomAccessFile(new File(queueDir(), "queue_data_0.mmq"), "rw")) {
            payload.seek(8 + 3);
            payload.write('X');
            payload.seek(16);
            payload.writeInt(-1);
        }
        assertEquals(QueueAdminTool.INVALID_ENTRIES, run(queueDir().getPath(), "validate-checksums"));
        assertEquals(String.join(System.lineSeparator(), "invalid entry: 0", "invalid entry: 1",
                ENTRIES + " entries validated, 2 invalid", ""), out());
    }

    @Test
    void validatesWhileAppenderIsOpen() {
        try (final Queue queue = Queue.open(queueDir(), OpenMode.CREATE,
                QueueConfig.configure().checksumMode(ChecksumMode.ON));
             final Appender appender = queue.createAppender()) {
            appender.append(new byte[8]);
            assertEquals(QueueAdminTool.OK, run(queueDir().getPath(), "validate-checksums"));
            assertEquals("1 entries validated, 0 invalid" + System.lineSeparator(), out());
        }
    }

    @Test
    void failsWhileQueueIsOpenForWriting() {
        final String dir = queueDir().getPath();
        try (final Queue ignored = Queue.open(queueDir(), OpenMode.CREATE,
                QueueConfig.configure().checksumMode(ChecksumMode.OFF))) {
            assertEquals(QueueAdminTool.ERROR, run(dir, "enable-checksums"));
            assertTrue(err().startsWith("Error: Queue queue is open for writing"), err());
        }
        assertEquals(QueueAdminTool.OK, run(dir, "enable-checksums"));
    }

    @Test
    void releasesAppenderIds() {
        final String dir = queueDir().getPath();
        try (final Queue queue = Queue.open(queueDir(), OpenMode.CREATE,
                QueueConfig.configure().checksumMode(ChecksumMode.OFF));
             final Appender ignored = queue.createAppender()) {
            assertEquals(QueueAdminTool.OK, run(dir, "release-ids"));
            assertEquals("Released appender IDs [0]" + System.lineSeparator(), out());
            out.reset();
            assertEquals(QueueAdminTool.OK, run(dir, "release-ids", "0", "1"));
            assertEquals("No appender IDs released, none were held" + System.lineSeparator(), out());
        }
    }

    @Test
    void rejectsInvalidAppenderIds() {
        createQueue(ChecksumMode.OFF);
        assertEquals(QueueAdminTool.ERROR, run(queueDir().getPath(), "release-ids", "x"));
        assertTrue(err().startsWith("Error: Invalid appender ID x"), err());
        err.reset();
        assertEquals(QueueAdminTool.ERROR, run(queueDir().getPath(), "release-ids", "256"));
        assertTrue(err().startsWith("Error: Invalid appender ID 256"), err());
        err.reset();
        assertEquals(QueueAdminTool.ERROR, run(queueDir().getPath(), "info", "0"));
        assertTrue(err().startsWith("Invalid arguments"), err());
    }

    @Test
    void copiesQueue() {
        createQueue(ChecksumMode.ON);
        final String copy = tempDir.resolve("copy").toString();
        assertEquals(QueueAdminTool.OK, run(queueDir().getPath(), "copy", copy));
        assertEquals("Copied " + ENTRIES + " entries to " + copy + System.lineSeparator(), out());
        assertEquals(ENTRIES, QueueAdmin.of(new File(copy)).size());
        out.reset();
        assertEquals(QueueAdminTool.ERROR, run(queueDir().getPath(), "copy", copy));
        assertTrue(err().startsWith("Error: Queue exists already"), err());
    }

    @Test
    void copiesWhileAppenderIsOpenOnlyLive() {
        createQueue(ChecksumMode.ON);
        final String copy = tempDir.resolve("copy").toString();
        try (final Queue queue = Queue.open(queueDir(), OpenMode.READ_WRITE);
             final Appender ignored = queue.createAppender()) {
            assertEquals(QueueAdminTool.ERROR, run(queueDir().getPath(), "copy", copy));
            assertTrue(err().startsWith("Error: Queue queue is open for writing"), err());
            assertEquals(QueueAdminTool.OK, run(queueDir().getPath(), "copy", "--live", copy));
            assertEquals("Copied " + ENTRIES + " entries to " + copy + System.lineSeparator(), out());
        }
    }

    @Test
    void truncatesQueue() {
        createQueue(ChecksumMode.ON);
        final String dir = queueDir().getPath();
        assertEquals(QueueAdminTool.OK, run(dir, "truncate", "100"));
        assertEquals("Removed " + (ENTRIES - 100) + " entries, 100 kept" + System.lineSeparator(), out());
        out.reset();
        assertEquals(QueueAdminTool.OK, run(dir, "truncate", "100"));
        assertEquals("No entries removed, the queue has no more than 100 entries" + System.lineSeparator(), out());
        assertEquals(100, QueueAdmin.of(queueDir()).size());
        assertEquals(QueueAdminTool.ERROR, run(dir, "truncate", "x"));
        assertTrue(err().startsWith("Error: Invalid size x"), err());
        err.reset();
        assertEquals(QueueAdminTool.ERROR, run(dir, "truncate"));
        assertTrue(err().startsWith("Invalid arguments"), err());
        err.reset();
        assertEquals(QueueAdminTool.ERROR, run(dir, "truncate", "--live", "1"));
        assertTrue(err().startsWith("Invalid arguments"), err());
    }

    @Test
    void compactsQueueAndDeletesEntries() {
        createQueue(ChecksumMode.ON);
        final String dir = queueDir().getPath();
        assertEquals(QueueAdminTool.OK, run(dir, "compact"));
        assertEquals("Compacted, " + ENTRIES + " entries" + System.lineSeparator(), out());
        out.reset();
        assertEquals(QueueAdminTool.OK, run(dir, "delete-entries", "3", "0"));
        assertEquals("Removed 2 entries" + System.lineSeparator(), out());
        assertEquals(ENTRIES - 2, QueueAdmin.of(queueDir()).size());
        assertEquals(QueueAdminTool.ERROR, run(dir, "delete-entries", String.valueOf(ENTRIES)));
        assertTrue(err().startsWith("Error: Invalid index " + ENTRIES), err());
        err.reset();
        assertEquals(QueueAdminTool.ERROR, run(dir, "delete-entries", "x"));
        assertTrue(err().startsWith("Error: Invalid index x"), err());
        err.reset();
        assertEquals(QueueAdminTool.ERROR, run(dir, "delete-entries"));
        assertTrue(err().startsWith("Invalid arguments"), err());
        err.reset();
        assertEquals(QueueAdminTool.ERROR, run(dir, "compact", "1"));
        assertTrue(err().startsWith("Invalid arguments"), err());
    }

    @Test
    void deletesUnusedFiles() {
        //payload file and rolled header file
        createQueue(ChecksumMode.ON);
        final String dir = queueDir().getPath();
        assertEquals(QueueAdminTool.OK, run(dir, "truncate", "0"));
        out.reset();
        assertEquals(QueueAdminTool.OK, run(dir, "delete-unused-files"));
        assertTrue(out().startsWith("deleted: "), out());
        assertTrue(out().endsWith("2 unused files deleted" + System.lineSeparator()), out());
        out.reset();
        assertEquals(QueueAdminTool.OK, run(dir, "delete-unused-files"));
        assertEquals("0 unused files deleted" + System.lineSeparator(), out());
    }

    private File queueDir() {
        return tempDir.resolve("queue").toFile();
    }

    /** Creates a queue with one appender's entries of 8 bytes each */
    private void createQueue(final ChecksumMode checksumMode) {
        try (final Queue queue = Queue.open(queueDir(), OpenMode.CREATE,
                QueueConfig.configure().rollPayloadFiles(false).checksumMode(checksumMode));
             final Appender appender = queue.createAppender()) {
            for (int i = 0; i < ENTRIES; i++) {
                appender.append(String.format("entry%03d", i).getBytes(StandardCharsets.US_ASCII));
            }
        }
    }

    private int run(final String... args) {
        return QueueAdminTool.run(new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8), args);
    }

    private String out() {
        return out.toString(StandardCharsets.UTF_8);
    }

    private String err() {
        return err.toString(StandardCharsets.UTF_8);
    }
}
