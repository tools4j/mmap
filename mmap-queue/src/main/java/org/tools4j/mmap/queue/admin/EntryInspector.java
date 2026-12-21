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
 * Receives the entries passed by {@link QueueAdmin#inspect(long, EntryInspector)}, in index order, the invalid ones
 * and gaps included, for instance to list them.
 */
@FunctionalInterface
public interface EntryInspector {
    /**
     * Invoked for an index, returning whether the inspection goes on.
     *
     * @param index           the index
     * @param appenderId      the ID of the appender of the entry, or -1 for a gap
     * @param payloadPosition the position of the entry in the payload files of its appender, or -1 for a gap
     * @param finding         why the entry is invalid, {@link EntryFinding#UNCHECKED UNCHECKED} if it follows the
     *                        durable index of a queue that syncs without checksums, or null if it is valid
     * @param entry           the entry, valid only during the call, if its data is readable, that is if it is valid
     *                        or the finding is {@linkplain EntryFinding#keepable() keepable}, null otherwise
     * @return true to go on, false to end the inspection
     */
    boolean inspect(long index, int appenderId, long payloadPosition, EntryFinding finding, Entry entry);
}
