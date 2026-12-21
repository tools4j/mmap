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

import org.tools4j.mmap.queue.admin.QueueAdmin;
import org.tools4j.mmap.queue.config.ChecksumMode;
import org.tools4j.mmap.queue.config.QueueLayoutConfig;

import java.io.File;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The command line tool {@code mmap-admin}, administering an existing queue through {@link QueueAdmin}, one command
 * per operation: printing its layout, validating, enabling or disabling the checksums of its entries, copying,
 * compacting and truncating it, deleting entries and unused files, and releasing the appender IDs of crashed
 * appenders. Prints its usage when run without arguments.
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
            Usage: mmap-admin <queue-dir> <command> [<argument>...]
            Administers an existing queue. info and validate-checksums only read the queue, also while it is in use.
            The other commands but release-ids have exclusive access: they fail while an appender is open, and
            opening the queue elsewhere waits until they are done; copy --live copies without. Close all instances
            of the queue before changing it.

            Commands:
              info                 prints the queue layout and the number of entries
              validate-checksums   validates the checksums of the entries appended so far and lists the invalid
                                   ones, exiting with code 1 if there are any
              enable-checksums     computes and stores the checksums of all entries, syncs them to disk and then
                                   switches checksums on; repeat it if it was interrupted
              disable-checksums    switches checksums off, ignoring the stored checksums from then on
              copy <dir> [--live]  copies the queue to a new queue in the given directory, validating the
                                   checksums; with --live without exclusive access, the entries appended so far
              compact              rewrites the queue in place with one appender, validating the checksums;
                                   repeat it if it was interrupted
              delete-entries <index>...
                                   removes the given entries by compacting the queue; the later entries move down
                                   by one index per removed entry
              truncate <size>      removes the entries from the given size on, keeping the first <size> entries
              delete-unused-files  deletes the files no entry refers to, for instance after truncate
              release-ids [<id>...]
                                   releases the given appender IDs, or all, held by appenders of processes that
                                   crashed; never use it while an appender of the queue is running

            Options:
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
        final String command = arguments.size() < 2 ? "" : arguments.get(1);
        final List<String> params = new ArrayList<>(arguments.subList(Math.min(2, arguments.size()), arguments.size()));
        final boolean live = command.equals("copy") && params.remove("--live");
        if (command.isEmpty() || arguments.get(0).startsWith("-") || params.stream().anyMatch(p -> p.startsWith("-"))
                || !validParamCount(command, params.size())) {
            err.println("Invalid arguments: " + String.join(" ", args));
            err.print(USAGE);
            return ERROR;
        }
        try {
            final File dir = new File(arguments.get(0));
            return switch (command) {
                case "info" -> info(out, dir, QueueAdmin.of(dir));
                case "validate-checksums" -> validateChecksums(out, QueueAdmin.of(dir));
                case "enable-checksums" -> enableChecksums(out, QueueAdmin.of(dir));
                case "disable-checksums" -> disableChecksums(out, QueueAdmin.of(dir));
                case "copy" -> copy(out, QueueAdmin.of(dir), new File(params.get(0)), live);
                case "compact" -> compact(out, QueueAdmin.of(dir));
                case "delete-entries" -> deleteEntries(out, QueueAdmin.of(dir), indices(params));
                case "truncate" -> truncate(out, QueueAdmin.of(dir), size(params.get(0)));
                case "delete-unused-files" -> deleteUnusedFiles(out, QueueAdmin.of(dir));
                case "release-ids" -> releaseIds(out, QueueAdmin.of(dir), appenderIds(params));
                default -> {
                    err.println("Unknown command: " + command);
                    err.print(USAGE);
                    yield ERROR;
                }
            };
        } catch (final RuntimeException e) {
            err.println("Error: " + e.getMessage());
            return ERROR;
        }
    }

    private static boolean validParamCount(final String command, final int count) {
        return switch (command) {
            case "release-ids" -> true;
            case "delete-entries" -> count > 0;
            case "copy", "truncate" -> count == 1;
            default -> count == 0;
        };
    }

    private static int info(final PrintStream out, final File dir, final QueueAdmin admin) {
        final QueueLayoutConfig layout = admin.layout();
        out.println("queue              : " + dir);
        out.println("entries            : " + admin.size());
        out.println("sync               : " + layout.syncMode());
        out.println("checksums          : " + layout.checksumMode());
        out.println("headerRegionSize   : " + layout.headerRegionSize());
        out.println("payloadRegionSize  : " + layout.payloadRegionSize());
        out.println("payloadOverlapSize : " + layout.payloadOverlapSize());
        out.println("headerFileSize     : " + layout.minHeaderFileSize() + " to " + layout.maxHeaderFileSize() +
                (layout.expandHeaderFile() ? ", expanded" : "") + (layout.rollHeaderFile() ? ", rolled" : ""));
        out.println("payloadFileSize    : " + layout.minPayloadFileSize() + " to " + layout.maxPayloadFileSize() +
                (layout.expandPayloadFiles() ? ", expanded" : "") + (layout.rollPayloadFiles() ? ", rolled" : ""));
        out.println("maxEntryLength     : " + layout.maxEntryLength());
        return OK;
    }

    private static int validateChecksums(final PrintStream out, final QueueAdmin admin) {
        final long[] invalid = {0};
        final long entries = admin.validateChecksums(index -> {
            if (invalid[0]++ < MAX_LISTED_INVALID_ENTRIES) {
                out.println("invalid entry: " + index);
            }
        });
        if (invalid[0] > MAX_LISTED_INVALID_ENTRIES) {
            out.println("... " + (invalid[0] - MAX_LISTED_INVALID_ENTRIES) + " more invalid entries");
        }
        out.println(entries + " entries validated, " + invalid[0] + " invalid");
        return invalid[0] == 0 ? OK : INVALID_ENTRIES;
    }

    private static int enableChecksums(final PrintStream out, final QueueAdmin admin) {
        if (admin.layout().checksumMode() == ChecksumMode.ON) {
            out.println("Checksums are on already");
        } else {
            out.println("Checksums enabled, " + admin.enableChecksums() + " entries checksummed");
        }
        return OK;
    }

    private static int disableChecksums(final PrintStream out, final QueueAdmin admin) {
        if (admin.layout().checksumMode() == ChecksumMode.OFF) {
            out.println("Checksums are off already");
        } else {
            admin.disableChecksums();
            out.println("Checksums disabled");
        }
        return OK;
    }

    private static int copy(final PrintStream out, final QueueAdmin admin, final File target, final boolean live) {
        out.println("Copied " + admin.copyTo(target, !live) + " entries to " + target);
        return OK;
    }

    private static int compact(final PrintStream out, final QueueAdmin admin) {
        out.println("Compacted, " + admin.compact() + " entries");
        return OK;
    }

    private static int deleteEntries(final PrintStream out, final QueueAdmin admin, final long[] indices) {
        out.println("Removed " + admin.deleteEntries(indices) + " entries");
        return OK;
    }

    private static long[] indices(final List<String> indices) {
        final long[] parsed = new long[indices.size()];
        for (int i = 0; i < parsed.length; i++) {
            try {
                parsed[i] = Long.parseLong(indices.get(i));
            } catch (final NumberFormatException e) {
                throw new IllegalArgumentException("Invalid index " + indices.get(i), e);
            }
        }
        return parsed;
    }

    private static int truncate(final PrintStream out, final QueueAdmin admin, final long size) {
        final long removed = admin.truncate(size);
        out.println(removed == 0 ? "No entries removed, the queue has no more than " + size + " entries" :
                "Removed " + removed + " entries, " + size + " kept");
        return OK;
    }

    private static int deleteUnusedFiles(final PrintStream out, final QueueAdmin admin) {
        final File[] deleted = admin.deleteUnusedFiles();
        for (final File file : deleted) {
            out.println("deleted: " + file);
        }
        out.println(deleted.length + " unused files deleted");
        return OK;
    }

    private static long size(final String size) {
        try {
            return Long.parseLong(size);
        } catch (final NumberFormatException e) {
            throw new IllegalArgumentException("Invalid size " + size, e);
        }
    }

    private static int releaseIds(final PrintStream out, final QueueAdmin admin, final int[] ids) {
        final int[] released = ids.length == 0 ? admin.releaseAllAppenderIds() : admin.releaseAppenderIds(ids);
        out.println(released.length == 0 ? "No appender IDs released, none were held" :
                "Released appender IDs " + Arrays.toString(released));
        return OK;
    }

    private static int[] appenderIds(final List<String> ids) {
        final int[] parsed = new int[ids.size()];
        for (int i = 0; i < parsed.length; i++) {
            try {
                parsed[i] = Integer.parseInt(ids.get(i));
            } catch (final NumberFormatException e) {
                throw new IllegalArgumentException("Invalid appender ID " + ids.get(i), e);
            }
        }
        return parsed;
    }
}
