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

import org.tools4j.mmap.queue.admin.EntryFinding;
import org.tools4j.mmap.queue.admin.QueueAdmin;
import org.tools4j.mmap.queue.admin.RepairDecision;
import org.tools4j.mmap.queue.api.Entry;
import org.tools4j.mmap.queue.api.Index;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static java.util.Objects.requireNonNull;

/**
 * The interactive repair of {@code mmap-admin}, in two phases, so that no lock is held while the user decides: first
 * the user decides what to do with each entry with a finding, read without a lock, then the repair replays the
 * decisions, aborting if it finds an entry other than the one decided, as the queue changed meanwhile.
 */
final class InteractiveRepair {
    /** The max indices listed per decision in the plan */
    static final int MAX_LISTED_INDICES = 20;

    private record Decided(EntryFinding finding, RepairDecision decision) {}

    private final BufferedReader in;
    private final PrintStream out;
    private final Map<Long, Decided> decisions = new HashMap<>();
    private final List<Long> kept = new ArrayList<>();
    private final List<Long> removed = new ArrayList<>();
    private long keptWithoutAsking;
    private long keepAllFrom = Long.MAX_VALUE;
    private long truncateIndex = Index.NULL;
    private boolean quit;
    private boolean changed;

    InteractiveRepair(final BufferedReader in, final PrintStream out) {
        this.in = requireNonNull(in);
        this.out = requireNonNull(out);
    }

    /**
     * Asks the user what to do with each entry with a finding from the given index on, until the user truncates or
     * quits.
     *
     * @param admin     the admin of the queue
     * @param fromIndex the index the repair starts checking at
     * @return false if the user quit
     */
    boolean decide(final QueueAdmin admin, final long fromIndex) {
        admin.inspect(fromIndex, this::onIndex);
        return !quit;
    }

    private boolean onIndex(final long index,
                            final int appenderId,
                            final long payloadPosition,
                            final EntryFinding finding,
                            final Entry entry) {
        if (finding == null) {
            return true;
        }
        if (index >= keepAllFrom && finding.keepable()) {
            keptWithoutAsking++;
            return true;
        }
        final RepairDecision decision = ask(index, appenderId, payloadPosition, finding, entry);
        if (decision == null) {
            quit = true;
            return false;
        }
        decisions.put(index, new Decided(finding, decision));
        if (decision == RepairDecision.KEEP) {
            kept.add(index);
        } else if (decision == RepairDecision.REMOVE) {
            removed.add(index);
        } else {
            truncateIndex = index;
        }
        return decision != RepairDecision.TRUNCATE;
    }

    /** Asks until the answer is valid, returning the decision, or null if the user quits */
    private RepairDecision ask(final long index,
                               final int appenderId,
                               final long payloadPosition,
                               final EntryFinding finding,
                               final Entry entry) {
        final boolean keepable = finding.keepable();
        final String question = QueueAdminTool.describe(index, appenderId, payloadPosition, finding, entry) + "  " +
                (keepable ? "[k]eep, [K]eep all following, [r]emove, [t]runcate here, [s]how, [q]uit? " :
                        "[r]emove, [t]runcate here, [q]uit? ");
        while (true) {
            final String answer = readLine(question);
            if (answer == null || answer.equals("q")) {
                return null;
            }
            if (answer.equals("r")) {
                return RepairDecision.REMOVE;
            }
            if (answer.equals("t")) {
                return RepairDecision.TRUNCATE;
            }
            if (keepable && answer.equals("k")) {
                return RepairDecision.KEEP;
            }
            if (keepable && answer.equals("K")) {
                keepAllFrom = index;
                return RepairDecision.KEEP;
            }
            if (keepable && answer.equals("s")) {
                QueueAdminTool.printHex(out, entry.buffer());
            }
        }
    }

    /**
     * Prints the question and returns the answer, trimmed, or null at the end of the input
     */
    private String readLine(final String question) {
        out.print(question);
        out.flush();
        try {
            final String line = in.readLine();
            if (line == null) {
                out.println();
                return null;
            }
            return line.trim();
        } catch (final IOException e) {
            throw new UncheckedIOException("Reading the answer failed: " + e, e);
        }
    }

    /**
     * Prints what the repair will do as decided.
     *
     * @param endIndex the index after the last entry with a header
     */
    void printPlan(final long endIndex) {
        if (!kept.isEmpty()) {
            out.println("keep     : " + (kept.size() + keptWithoutAsking) + " entries with a finding: " + list(kept) +
                    (keptWithoutAsking > 0 ? ", and " + keptWithoutAsking + " more after " + keepAllFrom : ""));
        }
        if (!removed.isEmpty()) {
            out.println("remove   : " + removed.size() + " entries (" + list(removed) + ")");
        }
        if (truncateIndex != Index.NULL) {
            out.println("truncate : at " + truncateIndex + ", removing " + (endIndex - truncateIndex) + " entries");
        }
        if (removed.isEmpty() && truncateIndex == Index.NULL) {
            out.println("remove   : none");
        }
    }

    private static String list(final List<Long> indices) {
        return indices.stream().limit(MAX_LISTED_INDICES).map(String::valueOf).collect(Collectors.joining(", ")) +
                (indices.size() > MAX_LISTED_INDICES ? " and " + (indices.size() - MAX_LISTED_INDICES) + " more" : "");
    }

    /**
     * Asks whether to apply the plan and returns whether the user answered yes.
     *
     * @return true for yes
     */
    boolean confirmApply() {
        final String answer = readLine("Apply? [y/N] ");
        return answer != null && (answer.equalsIgnoreCase("y") || answer.equalsIgnoreCase("yes"));
    }

    /**
     * Returns the decision for the entry as the user decided it, for the
     * {@link org.tools4j.mmap.queue.admin.RepairDecider} of the repair; aborts if the entry differs from the one
     * decided.
     *
     * @param index   the index of the entry
     * @param finding the finding
     * @return the decision
     */
    RepairDecision replay(final long index, final EntryFinding finding) {
        if (index >= keepAllFrom && finding.keepable() && !decisions.containsKey(index)) {
            return RepairDecision.KEEP;
        }
        final Decided decided = decisions.get(index);
        if (decided == null || decided.finding() != finding) {
            changed = true;
            return RepairDecision.ABORT;
        }
        return decided.decision();
    }

    /**
     * Returns whether the replay aborted, as the queue changed since the user decided.
     *
     * @return true if the queue changed
     */
    boolean changed() {
        return changed;
    }
}
