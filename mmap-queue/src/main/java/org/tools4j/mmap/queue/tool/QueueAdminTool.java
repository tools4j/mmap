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

import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.queue.api.Entry;
import org.tools4j.mmap.queue.api.EntryIterator;
import org.tools4j.mmap.queue.api.IndexReader;
import org.tools4j.mmap.queue.api.IterableContext;
import org.tools4j.mmap.queue.api.Queue;
import org.tools4j.mmap.queue.api.QueueAdmin;
import org.tools4j.mmap.queue.config.ChecksumMode;
import org.tools4j.mmap.queue.config.QueueLayoutConfig;

import java.io.File;
import java.io.PrintStream;
import java.util.Arrays;
import java.util.List;

/**
 * The command line tool {@code mmap-admin}, administering an existing queue: printing its layout and validating the
 * checksums of its entries through a read-only queue, also while it is in use, and enabling or disabling checksums
 * offline through {@link QueueAdmin}. Prints its usage when run without arguments.
 */
public enum QueueAdminTool {
    ;
    /** Exit code of a successful command */
    public static final int OK = 0;
    /** Exit code of a validation finding invalid entries */
    public static final int INVALID_ENTRIES = 1;
    /** Exit code of an invalid command line or a failed command */
    public static final int ERROR = 2;
    /** The max invalid entries listed by {@code validate-checksums}, all of them being counted */
    static final int MAX_LISTED_INVALID_ENTRIES = 100;

    static final String USAGE = """
            Usage: mmap-admin <queue-dir> <command> [--force]
            Administers an existing queue. info and validate-checksums only read the queue, also while it is in use.
            enable-checksums and disable-checksums change it offline, with exclusive access: they fail while an
            appender is open, and opening the queue elsewhere waits until they are done. Close all instances of the
            queue first.

            Commands:
              info                 prints the queue layout and the number of entries
              validate-checksums   validates the checksums of the entries appended so far and lists the invalid
                                   ones, exiting with code 1 if there are any
              enable-checksums     computes and stores the checksums of all entries, syncs them to disk and then
                                   switches checksums on; repeat it if it was interrupted
              disable-checksums    switches checksums off, ignoring the stored checksums from then on

            Options:
              --force              enable-checksums and disable-checksums: claims appender IDs held by appenders
                                   that are no longer running, e.g. after a crash; never use it while an appender
                                   is running
              --help               prints this help
            """;

    /**
     * Runs the tool and exits with its exit code.
     *
     * @param args the command line arguments
     */
    public static void main(final String... args) {
        System.exit(run(System.out, System.err, args));
    }

    /**
     * Runs the tool.
     *
     * @param out the stream for results and the usage
     * @param err the stream for errors
     * @param args the command line arguments
     * @return the exit code: {@link #OK}, {@link #INVALID_ENTRIES} or {@link #ERROR}
     */
    public static int run(final PrintStream out, final PrintStream err, final String... args) {
        final List<String> arguments = Arrays.asList(args);
        if (arguments.isEmpty() || arguments.contains("--help") || arguments.contains("-h")) {
            out.print(USAGE);
            return OK;
        }
        final boolean force = arguments.contains("--force");
        final List<String> positional = arguments.stream().filter(arg -> !arg.equals("--force")).toList();
        if (positional.size() != 2 || positional.stream().anyMatch(arg -> arg.startsWith("--"))) {
            err.println("Invalid arguments: " + String.join(" ", args));
            err.print(USAGE);
            return ERROR;
        }
        final File dir = new File(positional.get(0));
        try {
            return switch (positional.get(1)) {
                case "info" -> info(out, dir);
                case "validate-checksums" -> validateChecksums(out, dir);
                case "enable-checksums" -> enableChecksums(out, dir, force);
                case "disable-checksums" -> disableChecksums(out, dir, force);
                default -> {
                    err.println("Unknown command: " + positional.get(1));
                    err.print(USAGE);
                    yield ERROR;
                }
            };
        } catch (final RuntimeException e) {
            err.println("Error: " + e.getMessage());
            return ERROR;
        }
    }

    private static int info(final PrintStream out, final File dir) {
        try (final Queue queue = Queue.open(dir, OpenMode.READ_ONLY);
             final IndexReader indexReader = queue.createIndexReader()) {
            final QueueLayoutConfig layout = queue.layout();
            out.println("queue              : " + dir);
            out.println("entries            : " + indexReader.size());
            out.println("checksums          : " + layout.checksumMode());
            out.println("headerRegionSize   : " + layout.headerRegionSize());
            out.println("payloadRegionSize  : " + layout.payloadRegionSize());
            out.println("payloadOverlapSize : " + layout.payloadOverlapSize());
            out.println("headerFileSize     : " + layout.minHeaderFileSize() + " to " + layout.maxHeaderFileSize() +
                    (layout.expandHeaderFile() ? ", expanded" : "") + (layout.rollHeaderFile() ? ", rolled" : ""));
            out.println("payloadFileSize    : " + layout.minPayloadFileSize() + " to " + layout.maxPayloadFileSize() +
                    (layout.expandPayloadFiles() ? ", expanded" : "") + (layout.rollPayloadFiles() ? ", rolled" : ""));
            out.println("maxEntryLength     : " + layout.maxEntryLength());
        }
        return OK;
    }

    /** Validates the entries appended so far, also while appenders are running, as readers see complete entries only */
    private static int validateChecksums(final PrintStream out, final File dir) {
        long entries = 0;
        long invalid = 0;
        try (final Queue queue = Queue.open(dir, OpenMode.READ_ONLY);
             final EntryIterator iterator = queue.createEntryIterator();
             final IterableContext context = iterator.readingFromFirst()) {
            if (queue.layout().checksumMode() != ChecksumMode.ON) {
                throw new IllegalStateException("Checksums are off for queue " + dir);
            }
            for (final Entry entry : context) {
                if (entry.storedChecksum() != entry.computeChecksum()) {
                    if (invalid < MAX_LISTED_INVALID_ENTRIES) {
                        out.println("invalid entry: " + entry.index());
                    }
                    invalid++;
                }
                entries++;
            }
        }
        if (invalid > MAX_LISTED_INVALID_ENTRIES) {
            out.println("... " + (invalid - MAX_LISTED_INVALID_ENTRIES) + " more invalid entries");
        }
        out.println(entries + " entries validated, " + invalid + " invalid");
        return invalid == 0 ? OK : INVALID_ENTRIES;
    }

    private static int enableChecksums(final PrintStream out, final File dir, final boolean force) {
        try (final QueueAdmin admin = QueueAdmin.open(dir, force)) {
            if (admin.layout().checksumMode() == ChecksumMode.ON) {
                out.println("Checksums are on already");
            } else {
                out.println("Checksums enabled, " + admin.enableChecksums() + " entries checksummed");
            }
        }
        return OK;
    }

    private static int disableChecksums(final PrintStream out, final File dir, final boolean force) {
        try (final QueueAdmin admin = QueueAdmin.open(dir, force)) {
            if (admin.layout().checksumMode() == ChecksumMode.OFF) {
                out.println("Checksums are off already");
            } else {
                admin.disableChecksums();
                out.println("Checksums disabled");
            }
        }
        return OK;
    }
}
