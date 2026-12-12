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
package org.tools4j.mmap.queue.config;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;

/**
 * Whether a queue syncs its entries to disk, part of the {@linkplain QueueLayoutConfig queue layout}, since all
 * writers of a queue must agree on it. Selected by the system property
 * {@value QueueConfigurations#SYNC_MODE_PROPERTY}, see {@link QueueConfigurations#defaultSyncMode()}, or by
 * {@link QueueConfigurator#syncMode(SyncMode)}.
 * <p>
 * {@link #AUTO} is {@linkplain #resolve(File) resolved} when the queue is created and stored resolved, so the layout
 * of an existing queue is always {@link #ON} or {@link #OFF}.
 */
public enum SyncMode {
    /** Entries are synced to disk, so that they survive a crash of the operating system or a power loss. */
    ON,
    /**
     * Entries are not synced, for instance for a queue in memory, used to exchange data between processes, where
     * there is no disk to sync to.
     */
    OFF,
    /**
     * Off for a queue in memory, on a file system of type {@code tmpfs}, {@code ramfs} or {@code hugetlbfs}, and on
     * otherwise; the default. Off only if the file system is known to be in memory, since syncing in memory only costs
     * time, whereas not syncing on disk loses entries on a crash of the operating system.
     */
    AUTO;

    /**
     * Returns this sync mode resolved for a queue in the given directory, as when the queue is created: {@link #ON} and
     * {@link #OFF} as they are, and {@link #AUTO} as {@link #OFF} if the directory is on a file system in memory, of
     * type {@code tmpfs}, {@code ramfs} or {@code hugetlbfs}, and as {@link #ON} otherwise. Resolving {@link #AUTO}
     * reads the type of the file system of the directory.
     *
     * @param directory the directory of the queue, an existing directory
     * @return {@link #ON} or {@link #OFF}
     * @throws UncheckedIOException if this is {@link #AUTO} and the file system of the directory cannot be determined,
     *                              for instance as it does not exist
     */
    public SyncMode resolve(final File directory) {
        if (this != AUTO) {
            return this;
        }
        final String type;
        try {
            type = Files.getFileStore(directory.toPath()).type();
        } catch (final IOException e) {
            throw new UncheckedIOException("Determining the file system of queue directory " + directory +
                    " failed: " + e, e);
        }
        return switch (type) {
            case "tmpfs", "ramfs", "hugetlbfs" -> OFF;
            default -> ON;
        };
    }
}
