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

/**
 * Whether the appenders of a queue store a {@linkplain org.tools4j.mmap.queue.api.EntryHeader#storedChecksum()
 * checksum} with each entry, part of the {@linkplain QueueLayoutConfig queue layout}. Selected by the system property
 * {@value QueueConfigurations#CHECKSUMS_PROPERTY}, see {@link QueueConfigurations#defaultChecksumMode()}, or by
 * {@link QueueConfigurator#checksumMode(ChecksumMode)}.
 * <p>
 * {@link #AUTO} is {@linkplain #resolve(SyncMode) resolved} when the queue is created and stored resolved, so the
 * layout of an existing queue is always {@link #ON} or {@link #OFF}.
 */
public enum ChecksumMode {
    /** Checksums are stored with every entry: computing one reads the entry data once more when it is appended. */
    ON,
    /** No checksums are stored: the stored checksum of every entry is zero, and so is a computed one. */
    OFF,
    /**
     * Checksums as entries are synced to disk: on if the queue's {@linkplain QueueLayoutConfig#syncMode() sync mode}
     * resolves to {@link SyncMode#ON ON}, off if it resolves to {@link SyncMode#OFF OFF}, e.g. in memory on tmpfs,
     * where they would detect almost nothing; the default.
     */
    AUTO;

    /**
     * Returns this checksum mode resolved for a queue with the given sync mode, as when the queue is created:
     * {@link #ON} and {@link #OFF} as they are, and {@link #AUTO} as the sync mode.
     *
     * @param syncMode the sync mode of the queue, {@linkplain SyncMode#resolve(java.io.File) resolved}:
     *                 {@link SyncMode#ON ON} or {@link SyncMode#OFF OFF}
     * @return {@link #ON} or {@link #OFF}
     * @throws IllegalArgumentException if this is {@link #AUTO} and the sync mode is not resolved
     */
    public ChecksumMode resolve(final SyncMode syncMode) {
        if (this != AUTO) {
            return this;
        }
        return switch (syncMode) {
            case ON -> ON;
            case OFF -> OFF;
            case AUTO -> throw new IllegalArgumentException("Sync mode must be resolved to resolve checksum mode " +
                    "AUTO: " + syncMode);
        };
    }
}
