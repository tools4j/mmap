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
package org.tools4j.mmap.queue.impl;

import org.tools4j.mmap.core.base.ErrorListener;
import org.tools4j.mmap.core.base.LifecycleListener;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.queue.config.QueueConfig;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;

/**
 * Leaves queues as a crash would, for tests outside this package, such as those of {@code mmap-admin}.
 */
public enum CrashedQueues {
    ;

    /**
     * Leaves the queue as a writer crashing after the given durable index would: its term open.
     *
     * @param dir          the queue directory, of a closed queue that syncs
     * @param durableIndex the durable index, lower than the one stored
     */
    public static void crash(final File dir, final long durableIndex) {
        try (final QueueSyncFile syncFile = QueueSyncFile.open(new QueueFiles(dir).syncFile(), AccessMode.READ_WRITE,
                LifecycleListener.NO_OP, ErrorListener.NO_OP)) {
            syncFile.lowerDurableIndex(durableIndex);
            syncFile.startTerm(syncFile.storedIdentity());
            syncFile.sync();
        }
    }

    /**
     * Corrupts the first data byte of the entry, so that its checksum fails.
     *
     * @param dir    the queue directory
     * @param config the config the queue was created with
     * @param index  the index of the entry
     */
    public static void corruptData(final File dir, final QueueConfig config, final long index) {
        try {
            RecoveryScanTest.corruptData(dir, config, index);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Clears the header of the entry, leaving a gap.
     *
     * @param dir    the queue directory
     * @param config the config the queue was created with
     * @param index  the index of the entry
     */
    public static void clearHeader(final File dir, final QueueConfig config, final long index) {
        try {
            RecoveryScanTest.clearHeader(dir, config, index);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
