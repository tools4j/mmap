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

/**
 * How {@link QueueAdmin#repair(RepairStrategy)} repairs a queue: which entries it removes after the durable index, the
 * entries up to which are on disk and valid. Entries are invalid as defined by the recovery of a queue, see
 * {@link org.tools4j.mmap.queue.config.RecoveryMode RecoveryMode}.
 */
public enum RepairStrategy {
    /**
     * Removes the first invalid entry and all entries after it, also valid ones, so that the queue keeps a consistent
     * history; without checksums, keeps the entries up to the first gap, missing payload or invalid length.
     */
    TRUNCATE_AT_FIRST_INVALID,
    /**
     * Removes the invalid entries only; the entries after an invalid entry move down by one index, their checksums
     * stored anew, as the checksum of an entry covers its index. Only for queues with checksums, as without, a torn
     * payload with a valid length cannot be detected: to remove entries of a queue without checksums, decide for each
     * entry through {@link QueueAdmin#repair(RepairDecider)}.
     */
    REMOVE_INVALID,
    /**
     * Removes all entries after the durable index, also valid ones; all entries of a copy, whose durable index is not
     * trusted, as a copy is not known to be on disk.
     */
    TRUNCATE_TO_DURABLE
}
