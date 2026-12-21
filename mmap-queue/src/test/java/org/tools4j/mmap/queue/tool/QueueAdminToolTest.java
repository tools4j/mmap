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
import org.tools4j.mmap.queue.admin.QueueStatus;
import org.tools4j.mmap.queue.api.Appender;
import org.tools4j.mmap.queue.api.Queue;
import org.tools4j.mmap.queue.config.ChecksumMode;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.QueueConfigurator;
import org.tools4j.mmap.queue.config.SyncMode;
import org.tools4j.mmap.queue.impl.CrashedQueues;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit test for {@link QueueAdminTool}.
 */
class QueueAdminToolTest {
    private static final int ENTRIES = 150;
    private static final long DURABLE_INDEX = 99;
    private static final long CORRUPT_INDEX = 120;
    private static final long GAP_INDEX = 130;
    private static final String NL = System.lineSeparator();

    @TempDir
    Path tempDir;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();
    private InputStream in = InputStream.nullInputStream();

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
        assertTrue(value("sync").matches("ON|OFF"), out());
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
    void validatesQueueRequiringRecoveryUpToTheFirstGap() {
        createCrashedQueue();
        assertEquals(QueueAdminTool.INVALID_ENTRIES, run(queueDir().getPath(), "validate-checksums"));
        assertEquals("invalid entry: " + CORRUPT_INDEX + NL + GAP_INDEX + " entries validated, 1 invalid" + NL,
                out());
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
            assertTrue(err().startsWith("Error: Queue 'queue' is open for writing"), err());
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
            assertTrue(err().startsWith("Error: Queue 'queue' is open for writing"), err());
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

    @Test
    void printsInfoOfCleanQueue() {
        createQueue(config(ChecksumMode.ON));
        assertEquals(QueueAdminTool.OK, run(queueDir().getPath(), "info"));
        assertTrue(out().contains("writer             : none alive" + NL), out());
        assertTrue(out().contains("appender IDs held  : none" + NL), out());
        assertTrue(value("term").matches("\\d+, last closed \\d+, clean"), out());
        assertTrue(out().contains("durable index      : " + (ENTRIES - 1) + NL), out());
        assertTrue(value("boot ID").matches(".+, this boot|unknown"), out());
        assertTrue(out().contains("findings           : none, the queue is clean" + NL), out());
    }

    @Test
    void printsInfoOfCrashedQueueWithFindingsAndRemovals() {
        createCrashedQueue();
        assertEquals(QueueAdminTool.OK, run(queueDir().getPath(), "info"));
        assertTrue(out().contains(", not clean" + NL), out());
        assertTrue(out().contains("durable index      : " + DURABLE_INDEX + NL), out());
        assertTrue(out().contains("findings           : entries " + (DURABLE_INDEX + 1) + " to " + (ENTRIES - 1) +
                ": 1 GAP, 1 CHECKSUM, first invalid " + CORRUPT_INDEX + NL), out());
        assertTrue(out().contains("repair removes     : " + (ENTRIES - CORRUPT_INDEX) +
                " with --truncate-at-first-invalid, 2 with --remove-invalid, " + (ENTRIES - DURABLE_INDEX - 1) +
                " with --truncate-to-durable" + NL), out());
    }

    @Test
    void printsInfoWithoutFindingsOfQueueWithoutSyncOrWithWriter() {
        createQueue(config(ChecksumMode.ON).syncMode(SyncMode.OFF));
        assertEquals(QueueAdminTool.OK, run(queueDir().getPath(), "info"));
        assertTrue(out().contains("findings           : not checked, as the queue does not sync"), out());
        assertFalse(out().contains("term"), out());
        out.reset();
        try (final Queue ignored = Queue.open(queueDir(), OpenMode.READ_WRITE)) {
            assertEquals(QueueAdminTool.OK, run(queueDir().getPath(), "info"));
            assertTrue(out().contains("writer             : alive, the queue is open for writing" + NL), out());
        }
    }

    @Test
    void dumpsEntriesInRangeOrWithFindingsWithTheirData() {
        createCrashedQueue();
        final String dir = queueDir().getPath();
        assertEquals(QueueAdminTool.OK, run(dir, "dump", "3", "4"));
        assertEquals("3: appender 0, position 48, 8 bytes" + NL + "4: appender 0, position 64, 8 bytes" + NL +
                "2 entries listed, 0 with a finding" + NL, out());
        out.reset();
        assertEquals(QueueAdminTool.OK, run(dir, "dump", "--invalid", "--hex"));
        assertEquals(CORRUPT_INDEX + ": appender 0, position " + 16 * CORRUPT_INDEX + ", 8 bytes, CHECKSUM" + NL +
                "  00000000  9a 6e 74 72 79 31 32 30                           |.ntry120|" + NL +
                GAP_INDEX + ": no header, GAP" + NL +
                "2 entries listed, 2 with a finding" + NL, out());
        out.reset();
        assertEquals(QueueAdminTool.OK, run(dir, "dump", String.valueOf(ENTRIES - 1)));
        assertTrue(out().endsWith("1 entries listed, 0 with a finding" + NL), out());
        assertEquals(QueueAdminTool.ERROR, run(dir, "dump", "4", "3"));
        assertTrue(err().startsWith("Error: Invalid index range 4 to 3"), err());
        err.reset();
        assertEquals(QueueAdminTool.ERROR, run(dir, "dump", "1", "2", "3"));
        assertTrue(err().startsWith("Invalid arguments"), err());
    }

    @Test
    void repairsWithStrategyAfterDryRun() {
        createCrashedQueue();
        final String dir = queueDir().getPath();
        assertEquals(QueueAdminTool.OK, run(dir, "repair", "--remove-invalid", "--dry-run"));
        assertEquals("Dry run: repair --remove-invalid would remove 2 entries" + NL, out());
        out.reset();
        assertEquals(QueueAdminTool.OK, run(dir, "repair", "--remove-invalid"));
        assertEquals("Repaired, 2 entries removed" + NL, out());
        assertEquals(ENTRIES - 2, QueueAdmin.of(queueDir()).size());
        out.reset();
        assertEquals(QueueAdminTool.OK, run(dir, "repair", "--truncate-to-durable", "--dry-run"));
        assertEquals("Nothing to repair, the queue is clean" + NL, out());
    }

    @Test
    void repairsQueueWithoutSyncWithDryRunScanningAllEntries() {
        final QueueConfig config = config(ChecksumMode.ON).syncMode(SyncMode.OFF);
        createQueue(config);
        final String dir = queueDir().getPath();
        assertEquals(QueueAdminTool.OK, run(dir, "repair", "--truncate-at-first-invalid", "--dry-run"));
        assertEquals("Nothing to repair, the queue has no invalid entries" + NL, out());
        out.reset();
        CrashedQueues.corruptData(queueDir(), config, 10);
        assertEquals(QueueAdminTool.OK, run(dir, "repair", "--truncate-at-first-invalid", "--dry-run"));
        assertEquals("Dry run: repair --truncate-at-first-invalid would remove " + (ENTRIES - 10) + " entries" + NL,
                out());
    }

    @Test
    void rejectsRepairWithoutOrWithSeveralModes() {
        createCrashedQueue();
        final String dir = queueDir().getPath();
        assertEquals(QueueAdminTool.ERROR, run(dir, "repair"));
        assertTrue(err().startsWith("Invalid arguments"), err());
        err.reset();
        assertEquals(QueueAdminTool.ERROR, run(dir, "repair", "--dry-run"));
        assertTrue(err().startsWith("Invalid arguments"), err());
        err.reset();
        assertEquals(QueueAdminTool.ERROR, run(dir, "repair", "--interactive", "--remove-invalid"));
        assertTrue(err().startsWith("Invalid arguments"), err());
    }

    @Test
    void repairsInteractivelyAsDecidedAfterConfirmation() {
        createCrashedQueue();
        input("x", "s", "k", "k", "r", "y");
        assertEquals(QueueAdminTool.OK, run(queueDir().getPath(), "repair", "--interactive"));
        final String question = CORRUPT_INDEX + ": appender 0, position " + 16 * CORRUPT_INDEX +
                ", 8 bytes, CHECKSUM  [k]eep, [K]eep all following, [r]emove, [t]runcate here, [s]how, [q]uit? ";
        assertEquals(question + question +
                "  00000000  9a 6e 74 72 79 31 32 30                           |.ntry120|" + NL + question +
                GAP_INDEX + ": no header, GAP  [r]emove, [t]runcate here, [q]uit? " +
                GAP_INDEX + ": no header, GAP  [r]emove, [t]runcate here, [q]uit? " +
                "keep     : 1 entries with a finding: " + CORRUPT_INDEX + NL +
                "remove   : 1 entries (" + GAP_INDEX + ")" + NL +
                "Apply? [y/N] Repaired, 1 entries removed" + NL, out());
        out.reset();
        assertEquals(ENTRIES - 1, QueueAdmin.of(queueDir()).size());
        assertEquals(QueueAdminTool.OK, run(queueDir().getPath(), "validate-checksums"));
        assertEquals((ENTRIES - 1) + " entries validated, 0 invalid" + NL, out());
    }

    @Test
    void repairsInteractivelyOnlyIfConfirmedAndNotInDryRun() {
        createCrashedQueue();
        final String dir = queueDir().getPath();
        input("t");
        assertEquals(QueueAdminTool.OK, run(dir, "repair", "--interactive", "--dry-run"));
        assertTrue(out().endsWith("truncate : at " + CORRUPT_INDEX + ", removing " + (ENTRIES - CORRUPT_INDEX) +
                " entries" + NL + "Dry run: the queue is unchanged" + NL), out());
        out.reset();
        input("K", "r", "n");
        assertEquals(QueueAdminTool.OK, run(dir, "repair", "--interactive"));
        assertTrue(out().endsWith("Apply? [y/N] Not applied, the queue is unchanged" + NL), out());
        out.reset();
        input("k");
        assertEquals(QueueAdminTool.OK, run(dir, "repair", "--interactive"));
        assertTrue(out().endsWith("? " + NL + "Quit, the queue is unchanged" + NL), out());
        assertUnrepaired();
    }

    @Test
    void failsInteractiveRepairIfQueueChangedSinceDecided() {
        final QueueConfig config = createCrashedQueue();
        //corrupts another entry while the user confirms
        in = new InputStream() {
            private final byte[][] lines = {"k\n".getBytes(StandardCharsets.UTF_8),
                    "r\n".getBytes(StandardCharsets.UTF_8), "y\n".getBytes(StandardCharsets.UTF_8)};
            private int line;

            @Override
            public int read() {
                throw new UnsupportedOperationException();
            }

            @Override
            public int read(final byte[] buffer, final int offset, final int length) {
                if (line == lines.length) {
                    return -1;
                }
                if (line == lines.length - 1) {
                    CrashedQueues.corruptData(queueDir(), config, ENTRIES - 1);
                }
                final byte[] bytes = lines[line++];
                System.arraycopy(bytes, 0, buffer, offset, bytes.length);
                return bytes.length;
            }
        };
        assertEquals(QueueAdminTool.ERROR, run(queueDir().getPath(), "repair", "--interactive"));
        assertTrue(err().startsWith("Error: Queue '" + queueDir() + "' changed since its entries were decided"), err());
        assertUnrepaired();
    }

    @Test
    void breaksLocks() {
        createQueue(ChecksumMode.OFF);
        assertEquals(QueueAdminTool.OK, run(queueDir().getPath(), "break-locks"));
        assertEquals("Locks broken, no lock file was locked" + NL, out());
    }

    /** Asserts that the crashed queue is unchanged, its end index from the status, as readers wait for a repair */
    private void assertUnrepaired() {
        final QueueStatus status = QueueAdmin.of(queueDir()).status();
        assertEquals(ENTRIES, status.endIndex());
        assertFalse(status.syncStatus().clean());
    }

    /** Returns the value of the line of info with the given name */
    private String value(final String name) {
        return Arrays.stream(out().split(NL))
                .filter(line -> line.matches(Pattern.quote(name) + " +: .*"))
                .map(line -> line.substring(line.indexOf(": ") + 2))
                .findFirst()
                .orElseThrow(() -> new AssertionError("No " + name + " in " + out()));
    }

    private File queueDir() {
        return tempDir.resolve("queue").toFile();
    }

    /** Creates a queue with one appender's entries of 8 bytes each */
    private void createQueue(final ChecksumMode checksumMode) {
        createQueue(config(checksumMode).syncMode(SyncMode.AUTO));
    }

    private static QueueConfigurator config(final ChecksumMode checksumMode) {
        return QueueConfig.configure().rollPayloadFiles(false).checksumMode(checksumMode).syncMode(SyncMode.ON);
    }

    /** Creates a queue with one appender's entries of 8 bytes each */
    private void createQueue(final QueueConfig config) {
        try (final Queue queue = Queue.open(queueDir(), OpenMode.CREATE, config);
             final Appender appender = queue.createAppender()) {
            for (int i = 0; i < ENTRIES; i++) {
                appender.append(String.format("entry%03d", i).getBytes(StandardCharsets.US_ASCII));
            }
        }
    }

    /**
     * Creates a queue that syncs, with checksums, as if a writer crashed after the durable index, with a checksum
     * failure and a gap after it
     */
    private QueueConfig createCrashedQueue() {
        final QueueConfig config = config(ChecksumMode.ON);
        createQueue(config);
        CrashedQueues.crash(queueDir(), DURABLE_INDEX);
        CrashedQueues.corruptData(queueDir(), config, CORRUPT_INDEX);
        CrashedQueues.clearHeader(queueDir(), config, GAP_INDEX);
        return config;
    }

    private void input(final String... lines) {
        in = new ByteArrayInputStream((String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8));
    }

    private int run(final String... args) {
        return QueueAdminTool.run(in, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8), args);
    }

    private String out() {
        return out.toString(StandardCharsets.UTF_8);
    }

    private String err() {
        return err.toString(StandardCharsets.UTF_8);
    }
}
