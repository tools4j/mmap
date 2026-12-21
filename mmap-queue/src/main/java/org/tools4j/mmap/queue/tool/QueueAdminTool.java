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

import org.tools4j.mmap.core.buffer.MemoryBuffer;
import org.tools4j.mmap.queue.admin.EntryFinding;
import org.tools4j.mmap.queue.admin.QueueAdmin;
import org.tools4j.mmap.queue.admin.QueueStatus;
import org.tools4j.mmap.queue.admin.QueueStatus.Findings;
import org.tools4j.mmap.queue.admin.QueueStatus.InterruptedChange;
import org.tools4j.mmap.queue.admin.QueueStatus.SyncStatus;
import org.tools4j.mmap.queue.admin.QueueStatus.WriterState;
import org.tools4j.mmap.queue.admin.RepairStrategy;
import org.tools4j.mmap.queue.api.Entry;
import org.tools4j.mmap.queue.api.Index;
import org.tools4j.mmap.queue.config.ChecksumMode;
import org.tools4j.mmap.queue.config.QueueLayoutConfig;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The command line tool {@code mmap-admin}, administering an existing queue through {@link QueueAdmin}, one command
 * per operation: printing its status and entries, validating, enabling or disabling the checksums of its entries,
 * copying, compacting, truncating and repairing it, deleting entries and unused files, releasing the appender IDs of
 * crashed appenders and breaking stale locks. Prints its usage when run without arguments.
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
            Administers an existing queue. info, dump and validate-checksums only read the queue, also while it is
            in use. The other commands but release-ids and break-locks have exclusive access: they fail while the
            queue is open for writing, and opening the queue elsewhere waits until they are done; copy --live and
            repair --dry-run copy or read without. Close all instances of the queue before changing it.

            Commands:
              info                 prints the status of the queue: its layout, number of entries, whether a writer
                                   is alive, and if it syncs, whether it needs a repair, its invalid entries after
                                   the durable index and how many entries each repair would remove
              dump [<from> [<to>]] [--invalid] [--hex]
                                   lists the entries from index <from> to <to>, both included, by default all,
                                   with appender ID, payload position, length and finding; with --invalid only
                                   those with a finding, with --hex with their data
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
              repair <mode> [--dry-run]
                                   repairs the queue after a crash, removing invalid entries after the durable
                                   index, syncing the entries kept and marking the queue clean; with --dry-run
                                   prints what it would remove instead; repeat it if it was interrupted. Modes:
                --truncate-at-first-invalid
                                   removes the first invalid entry and all after it
                --remove-invalid   removes the invalid entries only, the later entries moving down; needs checksums
                --truncate-to-durable
                                   removes all entries after the durable index
                --interactive      asks what to do with each invalid entry, or, without checksums, with each entry
                                   after the durable index, then prints the plan and asks before applying it
              delete-unused-files  deletes the files no entry refers to, for instance after truncate
              release-ids [<id>...]
                                   releases the given appender IDs, or all, held by appenders of processes that
                                   crashed; never use it while an appender of the queue is running
              break-locks          deletes and recreates the lock files of the queue, left locked by a host that
                                   crashed on a network file system; never use it while any process on any host
                                   uses the queue

            Options:
              --help               prints this help
            """;

    private static final String LIVE = "--live";
    private static final String INVALID = "--invalid";
    private static final String HEX = "--hex";
    private static final String DRY_RUN = "--dry-run";
    private static final String INTERACTIVE = "--interactive";
    private static final Map<String, RepairStrategy> REPAIR_STRATEGIES = Arrays.stream(RepairStrategy.values())
            .collect(Collectors.toMap(QueueAdminTool::option, strategy -> strategy));

    /**
     * Runs the tool and exits with its exit code.
     *
     * @param args the command line arguments
     */
    public static void main(final String... args) {
        System.exit(run(System.in, System.out, System.err, args));
    }

    /**
     * Runs the tool.
     *
     * @param in   the stream for the answers of an interactive repair
     * @param out  the stream for results, questions and the usage
     * @param err  the stream for errors
     * @param args the command line arguments
     * @return the exit code: {@link #OK}, {@link #INVALID_ENTRIES} or {@link #ERROR}
     */
    public static int run(final InputStream in, final PrintStream out, final PrintStream err, final String... args) {
        final List<String> arguments = Arrays.asList(args);
        if (arguments.isEmpty() || arguments.contains("--help") || arguments.contains("-h")) {
            out.print(USAGE);
            return OK;
        }
        final String command = arguments.size() < 2 ? "" : arguments.get(1);
        final List<String> params = new ArrayList<>();
        final Set<String> options = new HashSet<>();
        for (final String argument : arguments.subList(Math.min(2, arguments.size()), arguments.size())) {
            if (argument.startsWith("-")) {
                options.add(argument);
            } else {
                params.add(argument);
            }
        }
        if (command.isEmpty() || arguments.get(0).startsWith("-") || !validArguments(command, params, options)) {
            err.println("Invalid arguments: " + String.join(" ", args));
            err.print(USAGE);
            return ERROR;
        }
        try {
            final File dir = new File(arguments.get(0));
            return switch (command) {
                case "info" -> info(out, dir, QueueAdmin.of(dir));
                case "dump" -> dump(out, QueueAdmin.of(dir), params, options);
                case "validate-checksums" -> validateChecksums(out, QueueAdmin.of(dir));
                case "enable-checksums" -> enableChecksums(out, QueueAdmin.of(dir));
                case "disable-checksums" -> disableChecksums(out, QueueAdmin.of(dir));
                case "copy" -> copy(out, QueueAdmin.of(dir), new File(params.get(0)), options.contains(LIVE));
                case "compact" -> compact(out, QueueAdmin.of(dir));
                case "delete-entries" -> deleteEntries(out, QueueAdmin.of(dir), indices(params));
                case "truncate" -> truncate(out, QueueAdmin.of(dir), size(params.get(0)));
                case "repair" -> repair(in, out, dir, QueueAdmin.of(dir), options);
                case "delete-unused-files" -> deleteUnusedFiles(out, QueueAdmin.of(dir));
                case "release-ids" -> releaseIds(out, QueueAdmin.of(dir), appenderIds(params));
                case "break-locks" -> breakLocks(out, QueueAdmin.of(dir));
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

    private static boolean validArguments(final String command, final List<String> params, final Set<String> options) {
        return switch (command) {
            case "release-ids" -> options.isEmpty();
            case "delete-entries" -> options.isEmpty() && !params.isEmpty();
            case "truncate" -> options.isEmpty() && params.size() == 1;
            case "copy" -> Set.of(LIVE).containsAll(options) && params.size() == 1;
            case "dump" -> Set.of(INVALID, HEX).containsAll(options) && params.size() <= 2;
            case "repair" -> params.isEmpty() && options.stream()
                    .filter(option -> option.equals(INTERACTIVE) || REPAIR_STRATEGIES.containsKey(option))
                    .count() == 1 && options.stream().allMatch(option -> option.equals(DRY_RUN) ||
                    option.equals(INTERACTIVE) || REPAIR_STRATEGIES.containsKey(option));
            default -> options.isEmpty() && params.isEmpty();
        };
    }

    /** Returns the command line option of the strategy, its name in lower case with dashes */
    static String option(final RepairStrategy strategy) {
        return "--" + strategy.name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    private static int info(final PrintStream out, final File dir, final QueueAdmin admin) {
        final QueueStatus status = admin.status();
        final QueueLayoutConfig layout = status.layout();
        out.println("queue              : " + dir);
        out.println("entries            : " + (status.endIndex() == Index.NULL ? "unknown, a change was interrupted" :
                status.endIndex()));
        if (status.interruptedChange() != InterruptedChange.NONE) {
            out.println("interrupted change : " + lowerCase(status.interruptedChange()) +
                    ", completed by the next command changing the queue");
        }
        out.println("writer             : " + switch (status.writerState()) {
            case NONE -> "none alive";
            case ALIVE -> "alive, the queue is open for writing";
            case UNKNOWN -> "unknown, the lock files are not writable";
        });
        out.println("appender IDs held  : " + (status.appenderIds().length == 0 ? "none" :
                Arrays.stream(status.appenderIds()).mapToObj(String::valueOf).collect(Collectors.joining(", "))));
        out.println("sync               : " + layout.syncMode());
        final SyncStatus sync = status.syncStatus();
        final boolean clean = sync != null && sync.clean() && !sync.failed();
        if (sync != null) {
            out.println("term               : " + sync.term() + ", last closed " + sync.closedTerm() +
                    (sync.clean() ? ", clean" : ", not clean"));
            out.println("durable index      : " + (sync.durableIndex() == Index.NULL ? "none" : sync.durableIndex()) +
                    (sync.copy() ? ", not trusted, as the queue is a copy" : ""));
            if (sync.failed()) {
                out.println("sync failed        : writers are refused until the queue is repaired");
            }
            out.println("boot ID            : " + (sync.bootId() == null ? "unknown" : sync.bootId() +
                    (sync.thisBoot() ? ", this boot" : ", another host, or before a reboot")));
        }
        final Findings findings = status.findings();
        if (findings == null) {
            out.println("findings           : not checked, " + (
                    status.interruptedChange() != InterruptedChange.NONE ? "as a change was interrupted" :
                    sync == null ? "as the queue does not sync: dump --invalid lists the invalid entries" :
                    "while a writer is alive"));
        } else if (clean) {
            out.println("findings           : none, the queue is clean");
        } else {
            out.println("findings           : " + describe(findings));
            out.println("repair removes     : " + Arrays.stream(RepairStrategy.values())
                    .map(strategy -> removedBy(findings, strategy) + " with " + option(strategy))
                    .collect(Collectors.joining(", ")));
        }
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

    private static String describe(final Findings findings) {
        if (findings.fromIndex() >= findings.endIndex()) {
            return "no entries after the durable index";
        }
        return "entries " + findings.fromIndex() + " to " + (findings.endIndex() - 1) + ": " +
                (findings.counts().isEmpty() ? "all valid" : findings.counts().entrySet().stream()
                        .map(count -> count.getValue() + " " + count.getKey())
                        .collect(Collectors.joining(", "))) +
                (findings.firstInvalidIndex() == Index.NULL ? "" : ", first invalid " + findings.firstInvalidIndex());
    }

    private static String removedBy(final Findings findings, final RepairStrategy strategy) {
        final long removed = findings.removedBy(strategy);
        return removed < 0 ? "none (needs checksums)" : String.valueOf(removed);
    }

    private static String lowerCase(final Enum<?> constant) {
        return constant.name().toLowerCase(Locale.ROOT);
    }

    private static int dump(final PrintStream out,
                            final QueueAdmin admin,
                            final List<String> params,
                            final Set<String> options) {
        final long from = params.isEmpty() ? Index.FIRST : index(params.get(0));
        final long to = params.size() < 2 ? Long.MAX_VALUE : index(params.get(1));
        if (to < from) {
            throw new IllegalArgumentException("Invalid index range " + from + " to " + to);
        }
        final boolean invalidOnly = options.contains(INVALID);
        final boolean hex = options.contains(HEX);
        final long[] listed = {0};
        final long[] withFinding = {0};
        admin.inspect(from, (index, appenderId, payloadPosition, finding, entry) -> {
            if (finding != null) {
                withFinding[0]++;
            }
            if (finding != null || !invalidOnly) {
                listed[0]++;
                out.println(describe(index, appenderId, payloadPosition, finding, entry));
                if (hex && entry != null) {
                    printHex(out, entry.buffer());
                }
            }
            return index < to;
        });
        out.println(listed[0] + " entries listed, " + withFinding[0] + " with a finding");
        return OK;
    }

    /** Returns a description of the entry, as passed to an {@link org.tools4j.mmap.queue.admin.EntryInspector} */
    static String describe(final long index,
                           final int appenderId,
                           final long payloadPosition,
                           final EntryFinding finding,
                           final Entry entry) {
        return index + ": " + (appenderId < 0 ? "no header" : "appender " + appenderId + ", position " +
                payloadPosition + (entry == null ? "" : ", " + entry.buffer().capacity() + " bytes")) +
                (finding == null ? "" : ", " + finding);
    }

    /** Prints the bytes of the buffer, 16 per line, in hex and as printable ASCII characters */
    static void printHex(final PrintStream out, final MemoryBuffer buffer) {
        final StringBuilder line = new StringBuilder();
        for (int offset = 0; offset < buffer.capacity(); offset += 16) {
            line.setLength(0);
            line.append(String.format("  %08x ", offset));
            final int end = Math.min(offset + 16, buffer.capacity());
            for (int i = offset; i < offset + 16; i++) {
                line.append(i - offset == 8 ? "  " : " ");
                line.append(i < end ? String.format("%02x", buffer.getByte(i) & 0xff) : "  ");
            }
            line.append("  |");
            for (int i = offset; i < end; i++) {
                final int ch = buffer.getByte(i) & 0xff;
                line.append(ch >= 0x20 && ch < 0x7f ? (char) ch : '.');
            }
            out.println(line.append('|'));
        }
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
            parsed[i] = index(indices.get(i));
        }
        return parsed;
    }

    private static long index(final String index) {
        try {
            return Long.parseLong(index);
        } catch (final NumberFormatException e) {
            throw new IllegalArgumentException("Invalid index " + index, e);
        }
    }

    private static int truncate(final PrintStream out, final QueueAdmin admin, final long size) {
        final long removed = admin.truncate(size);
        out.println(removed == 0 ? "No entries removed, the queue has no more than " + size + " entries" :
                "Removed " + removed + " entries, " + size + " kept");
        return OK;
    }

    private static int repair(final InputStream in,
                              final PrintStream out,
                              final File dir,
                              final QueueAdmin admin,
                              final Set<String> options) {
        final RepairStrategy strategy = options.stream()
                .map(REPAIR_STRATEGIES::get)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(null);
        final boolean dryRun = options.contains(DRY_RUN);
        if (strategy != null && !dryRun) {
            out.println("Repaired, " + admin.repair(strategy) + " entries removed");
        } else {
            final Findings findings = findingsToRepair(out, dir, admin);
            if (findings != null && strategy != null) {
                printDryRun(out, dir, findings, strategy);
            } else if (findings != null) {
                repairInteractively(in, out, dir, admin, findings, dryRun);
            }
        }
        return OK;
    }

    private static void printDryRun(final PrintStream out,
                                    final File dir,
                                    final Findings findings,
                                    final RepairStrategy strategy) {
        final long removed = findings.removedBy(strategy);
        if (removed < 0) {
            throw new IllegalStateException("The invalid entries of queue '" + dir + "' cannot be removed, as " +
                    "without checksums, a torn payload with a valid length cannot be detected: decide for each " +
                    "entry with repair " + INTERACTIVE);
        }
        out.println("Dry run: repair " + option(strategy) + " would remove " + removed + " entries");
    }

    private static void repairInteractively(final InputStream in,
                                            final PrintStream out,
                                            final File dir,
                                            final QueueAdmin admin,
                                            final Findings findings,
                                            final boolean dryRun) {
        final InteractiveRepair repair = new InteractiveRepair(
                new BufferedReader(new InputStreamReader(in)), out);
        if (!repair.decide(admin, findings.fromIndex())) {
            out.println("Quit, the queue is unchanged");
            return;
        }
        repair.printPlan(findings.endIndex());
        if (dryRun) {
            out.println("Dry run: the queue is unchanged");
            return;
        }
        if (!repair.confirmApply()) {
            out.println("Not applied, the queue is unchanged");
            return;
        }
        final long removed = admin.repair((index, finding, entry) -> repair.replay(index, finding));
        if (repair.changed()) {
            throw new IllegalStateException("Queue '" + dir + "' changed since its entries were decided, and is " +
                    "unchanged by the repair: run repair " + INTERACTIVE + " again");
        }
        out.println("Repaired, " + removed + " entries removed");
    }

    /**
     * Returns the findings of the entries a repair checks, the ones after the trusted durable index, or all of a queue
     * that does not sync, or null if there is nothing to repair
     */
    private static Findings findingsToRepair(final PrintStream out, final File dir, final QueueAdmin admin) {
        final QueueStatus status = admin.status();
        switch (status.interruptedChange()) {
            case COMPACTION -> throw new IllegalStateException("A compaction of queue '" + dir + "' was " +
                    "interrupted: complete it first with compact");
            case REPAIR -> throw new IllegalStateException("A repair of queue '" + dir + "' was interrupted: " +
                    "complete it first with repair " + option(RepairStrategy.TRUNCATE_AT_FIRST_INVALID) +
                    ", which then finds the queue repaired");
            case NONE -> {}
        }
        if (status.writerState() == WriterState.ALIVE) {
            throw new IllegalStateException("Queue '" + dir + "' is open for writing: close the queue instances " +
                    "opened for writing first");
        }
        final SyncStatus sync = status.syncStatus();
        if (sync != null) {
            if (sync.clean() && !sync.failed()) {
                out.println("Nothing to repair, the queue is clean");
                return null;
            }
            return status.findings();
        }
        final boolean checksums = status.layout().checksumMode() == ChecksumMode.ON;
        final Map<EntryFinding, Long> counts = new EnumMap<>(EntryFinding.class);
        final long[] firstInvalidIndex = {Index.NULL};
        final long endIndex = admin.inspect(Index.FIRST, (index, appenderId, payloadPosition, finding, entry) -> {
            if (finding != null) {
                counts.merge(finding, 1L, Long::sum);
                if (firstInvalidIndex[0] == Index.NULL) {
                    firstInvalidIndex[0] = index;
                }
            }
            return true;
        });
        if (counts.isEmpty()) {
            out.println("Nothing to repair, the queue has no invalid entries");
            return null;
        }
        return new Findings(Index.FIRST, endIndex, counts, firstInvalidIndex[0], checksums);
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

    private static int breakLocks(final PrintStream out, final QueueAdmin admin) {
        final File[] locked = admin.breakLocks();
        for (final File file : locked) {
            out.println("locked: " + file);
        }
        out.println(locked.length == 0 ? "Locks broken, no lock file was locked" : "Locks broken, " + locked.length +
                " lock files were locked, by stale locks, or by processes still using the queue");
        return OK;
    }
}
