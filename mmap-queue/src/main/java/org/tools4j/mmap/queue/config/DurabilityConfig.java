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

import org.tools4j.mmap.mapping.api.AsyncRuntime;

import java.util.function.Supplier;

/**
 * Configuration of the durability of a queue instance: how often its entries are synced to disk in the background,
 * the runtime syncing them, and how the queue is recovered after a crash. It is not part of the queue layout: whether the queue syncs at all is its
 * {@linkplain QueueLayoutConfig#syncMode() sync mode}, stored with the queue.
 * <p>
 * The {@link #getDefault() default} configuration is defined through system properties, see
 * {@link QueueConfigurations}. Custom configurations are built with a {@link DurabilityConfigurator} obtained through
 * {@link #configure()}.
 */
public interface DurabilityConfig {
    /**
     * Returns the interval in nanoseconds at which the entries appended so far are synced in the background, or zero
     * to sync only when requested. Requests are served right away also with an interval. The pages the appenders are
     * still writing are left out unless requested, so that entries are durable within the
     * {@linkplain #activeWindowSyncIntervalNanos() active window sync interval} plus one interval.
     *
     * @return the sync interval in nanoseconds, zero to sync only on request
     */
    long syncIntervalNanos();

    /**
     * Returns the interval in nanoseconds at which the pages the appenders are still writing are synced. A round leaves
     * them out unless a requested entry is in them, as syncing them makes the appenders' next writes to them take page
     * faults; pages still being written a round later are synced once this interval has passed since they were last
     * synced, so that entries are durable within this interval plus one sync interval.
     *
     * @return the interval in nanoseconds after which pages still being written are synced, zero to sync them in every
     *         round
     */
    long activeWindowSyncIntervalNanos();

    /**
     * Returns the supplier of the runtime syncing the entries in the background, invoked once per queue instance when
     * it first needs to sync. Syncing takes milliseconds per round, so the runtime should not be one used for mapping.
     *
     * @return the supplier of the syncer runtime
     */
    Supplier<? extends AsyncRuntime> syncerRuntimeSupplier();

    /**
     * Returns the max sync lag: syncing lags behind if the entries committed when it got busy are not synced after
     * this time, which is reported to the error listener of the queue as a warning, at most once per minute, stating
     * how long they take to sync, projected from the progress so far. Syncing is busy when the backlog takes more than
     * one round. The time entries wait for the next sync round, up to the sync interval, is not counted.
     *
     * @return the max sync lag in nanoseconds, or zero to not warn of lagging behind
     */
    long maxSyncLagNanos();

    /**
     * Returns the max sync round time: a single sync round taking longer stalled, which is reported to the error
     * listener of the queue as a warning, at most once per minute, after the round. A round syncs the entries appended
     * since the previous one, at most 64 MB of payload, which a disk usually syncs in milliseconds; rounds taking
     * longer point to a disk or file system that stalls, or that is slow, while lagging behind is reported for the
     * {@linkplain #maxSyncLagNanos() max sync lag}.
     *
     * @return the max sync round time in nanoseconds, or zero to not warn of stalled rounds
     */
    long maxSyncRoundTimeNanos();

    /**
     * Returns the close timeout: the time closing the queue waits for the final sync of the entries appended through
     * it. The final sync runs during the first four fifths of the timeout, then it is abandoned after the current
     * round; timeouts are reported to the error listener of the queue, as entries may not be durable then.
     *
     * @return the close timeout in nanoseconds, positive
     */
    long closeTimeoutNanos();

    /**
     * Returns the recovery mode: how the queue is recovered if the queue instance is the first writer to open it and
     * the queue is not clean, after a crash of a writer, or for a copy of the queue.
     *
     * @return the recovery mode
     */
    RecoveryMode recoveryMode();

    /**
     * Returns an immutable snapshot of this configuration, or this configuration itself if it is immutable already.
     *
     * @return an immutable durability configuration with the values of this configuration
     */
    DurabilityConfig toImmutableDurabilityConfig();

    /**
     * Returns a new configurator to build a durability configuration, with values not set explicitly taken from the
     * {@link #getDefault() default} configuration.
     *
     * @return a new durability configurator
     */
    static DurabilityConfigurator configure() {
        return DurabilityConfigurator.configure();
    }

    /**
     * Returns the default durability configuration, with values defined through system properties.
     *
     * @return the default durability configuration
     * @see QueueConfigurations
     */
    static DurabilityConfig getDefault() {
        return QueueConfigurations.defaultDurabilityConfig();
    }
}
