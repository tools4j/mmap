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
 * How the first writer to open a queue recovers it if it is not clean, after a crash of a writer, or for a copy of the
 * queue: invalid entries after the durable index are found by scanning the headers up to the end of the header
 * files, as an invalid entry may be followed by valid ones. An entry is invalid if its header is missing while a later
 * one is not, if its payload is missing or its length invalid, or if it fails its checksum. Without checksums, a torn
 * payload with a valid length cannot be detected. Applies to queues that {@linkplain SyncMode#ON sync} only, as the
 * durable index tells which entries are on disk.
 * <p>
 * Part of the {@link DurabilityConfig} of a queue instance, not of the layout: the mode of the first writer applies.
 * Selected by the system property {@value QueueConfigurations#RECOVERY_MODE_PROPERTY}, see
 * {@link QueueConfigurations#defaultRecoveryMode()}, or by
 * {@link DurabilityConfigurator#recoveryMode(RecoveryMode)}.
 */
public enum RecoveryMode {
    /**
     * Removes the first invalid entry and all entries after it, also valid ones, so that the queue keeps a consistent
     * history.
     */
    AUTO_TRUNCATE_AT_FIRST_INVALID,
    /**
     * Removes all entries after the durable index, also valid ones, giving the same result after any crash; after a
     * crash of the JVM only, readers of other processes may have read the entries it removes, so use it with readers
     * reading {@linkplain ReaderConfig#durableOnly() durable entries only}.
     */
    AUTO_TRUNCATE_TO_DURABLE,
    /**
     * Keeps all entries if all are valid, and otherwise fails to open the queue with a
     * {@link org.tools4j.mmap.queue.api.RecoveryRequiredException RecoveryRequiredException}, changing nothing, so
     * that the queue can be inspected and repaired through {@link org.tools4j.mmap.queue.admin.QueueAdmin QueueAdmin};
     * without checksums, it fails if there are any entries after the durable index; the default, as removing entries
     * is a decision for the application.
     */
    MANUAL
}
