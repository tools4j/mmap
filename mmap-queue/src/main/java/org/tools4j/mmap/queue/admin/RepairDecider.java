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
package org.tools4j.mmap.queue.admin;

import org.tools4j.mmap.queue.api.Entry;

/**
 * Decides what {@link QueueAdmin#repair(RepairDecider)} does with an entry it found invalid, or could not check, for
 * instance by asking the user, or by validating the data as the application defines it, which also works for queues
 * without checksums. The repair passes the entries to the decider in index order, and changes the queue only once
 * all are decided, so that the decider may take its time, and the queue is unchanged if it aborts or throws.
 */
@FunctionalInterface
public interface RepairDecider {
    /**
     * Returns what to do with the entry.
     *
     * @param index   the index of the entry
     * @param finding why the entry is invalid, or that it cannot be checked
     * @param entry   the entry, valid only during the call, if its data is readable, that is if the finding is
     *                {@linkplain EntryFinding#keepable() keepable}, null otherwise
     * @return the decision, {@link RepairDecision#KEEP KEEP} only for a keepable finding
     */
    RepairDecision decide(long index, EntryFinding finding, Entry entry);
}
