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

import org.tools4j.mmap.queue.config.SyncMode;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

/**
 * The sync file of a queue whose {@linkplain org.tools4j.mmap.queue.config.QueueLayoutConfig#syncMode() sync mode} is
 * {@link SyncMode#ON ON}, holding the durable index and the record of the last sync. The file is binary,
 * little-endian, and has 128 bytes; its format is covered by the format version of the {@link QueueMetaFile meta file}:
 * <pre>
 *     offset  size  field
 *          0     8  persisted durable index + 1, zero if nothing is durable; written before the file is synced
 *          8     8  sync counter, incremented by every sync
 *         16    16  boot ID of the host at the last sync
 *         32     8  file identity at the last sync, a hash of the file key, zero if unknown
 *         40     4  flags: bit 0 failed, set when a sync fails and never cleared but by repair; other bits zero
 *         44    20  reserved, zero
 *         64     8  visible durable index + 1, zero if nothing is durable; written after the file is synced
 *         72    56  reserved, zero
 * </pre>
 * The visible durable index is on its own cache line, as readers poll it while the syncer writes the other values.
 * <p>
 * The file is created zero-filled with the queue, under the meta file's lock, before the meta file is complete.
 */
enum QueueSyncFile {
    ;
    static final int LENGTH = 128;

    /**
     * Creates the sync file zero-filled, replacing the file of an incomplete queue creation, and syncs it.
     *
     * @param file the sync file
     * @throws IOException if creating or syncing the file fails
     */
    static void create(final File file) throws IOException {
        try (final RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
            raf.setLength(0);
            raf.setLength(LENGTH);
            raf.getChannel().force(true);
        }
    }
}
