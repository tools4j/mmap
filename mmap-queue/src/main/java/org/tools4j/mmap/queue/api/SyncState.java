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
package org.tools4j.mmap.queue.api;

/**
 * The state of syncing the entries of a queue to disk, as returned by {@link Durability#syncState()}.
 */
public enum SyncState {
    /**
     * The queue does not sync its entries, as its {@linkplain org.tools4j.mmap.queue.config.QueueLayoutConfig#syncMode()
     * sync mode} is off, or it was opened lazily and does not exist yet; no entry is durable.
     */
    OFF,
    /** The queue syncs its entries, and no sync has failed. */
    OK,
    /**
     * The queue was not clean when this queue instance opened it for reading, after a crash of a writer, and no writer
     * was alive to have recovered it: its readers find no entries until a writer opens the queue and recovers it.
     */
    RECOVERY_PENDING,
    /**
     * Syncing of this queue instance was aborted after an error other than a failed sync, for instance a file that
     * could not be mapped: its entries are synced no more by this queue instance until syncing is
     * {@linkplain Durability#startSyncing() started} again, or the queue is reopened. Other queue instances are not
     * affected.
     */
    ABORTED,
    /**
     * A sync of the queue failed, in this or another process: its entries are synced no more, and the durable index
     * stays where it is, until the queue is repaired, since after a failed sync the operating system may report later
     * syncs as successful although the data did not reach the disk. The entries themselves are intact.
     */
    FAILED
}
