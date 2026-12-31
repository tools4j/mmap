/*
 * The MIT License (MIT)
 *
 * Copyright (c) 2016-2027 tools4j.org (Marco Terzer, Anton Anufriev)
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

import org.tools4j.mmap.core.idle.Idler;
import org.tools4j.mmap.mapping.api.AsyncRuntime;
import org.tools4j.mmap.mapping.config.SharingPolicy;
import org.tools4j.mmap.queue.impl.DurabilityConfiguratorImpl;

import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Configurator to build a {@link DurabilityConfig}; values not set explicitly are taken from the defaults the
 * configurator was created with.
 * <p>
 * The {@code syncerRuntime..(..)} methods are alternative ways to define the
 * {@linkplain #syncerRuntimeSupplier() runtime supplier}; the last one invoked takes effect.
 */
public interface DurabilityConfigurator extends DurabilityConfig {
    /**
     * Sets the interval at which the entries appended so far are synced in the background.
     *
     * @param interval the sync interval, zero to sync only on request
     * @param unit     the unit of the interval
     * @return this configurator for method chaining
     * @throws IllegalArgumentException if the interval is negative
     */
    DurabilityConfigurator syncInterval(long interval, TimeUnit unit);

    /**
     * Sets the interval at which the pages the appenders are still writing are synced.
     *
     * @param interval the interval after which pages still being written are synced, zero to sync them in every round
     * @param unit     the unit of the interval
     * @return this configurator for method chaining
     * @throws IllegalArgumentException if the interval is negative
     * @see #activeWindowSyncIntervalNanos()
     */
    DurabilityConfigurator activeWindowSyncInterval(long interval, TimeUnit unit);

    /**
     * Sets the max sync lag: syncing lags behind if the entries committed when it got busy are not synced after this
     * time, which is reported as a warning.
     *
     * @param maxSyncLag the max sync lag, zero to not warn of lagging behind
     * @param unit       the unit of the max sync lag
     * @return this configurator for method chaining
     * @throws IllegalArgumentException if the max sync lag is negative
     * @see #maxSyncLagNanos()
     */
    DurabilityConfigurator maxSyncLag(long maxSyncLag, TimeUnit unit);

    /**
     * Sets the max sync round time: a single sync round taking longer stalled, which is reported as a warning.
     *
     * @param maxSyncRoundTime the max sync round time, zero to not warn of stalled rounds
     * @param unit             the unit of the max sync round time
     * @return this configurator for method chaining
     * @throws IllegalArgumentException if the max sync round time is negative
     * @see #maxSyncRoundTimeNanos()
     */
    DurabilityConfigurator maxSyncRoundTime(long maxSyncRoundTime, TimeUnit unit);

    /**
     * Sets the close timeout: the time closing the queue waits for the final sync of the entries appended through it.
     *
     * @param timeout the close timeout, positive
     * @param unit    the unit of the timeout
     * @return this configurator for method chaining
     * @throws IllegalArgumentException if the timeout is not positive
     * @see #closeTimeoutNanos()
     */
    DurabilityConfigurator closeTimeout(long timeout, TimeUnit unit);

    /**
     * Sets the recovery mode: how the queue is recovered if the queue instance is the first writer to open it and the
     * queue is not clean.
     *
     * @param recoveryMode the recovery mode
     * @return this configurator for method chaining
     * @see #recoveryMode()
     */
    DurabilityConfigurator recoveryMode(RecoveryMode recoveryMode);

    /**
     * Sets the runtime syncing the entries of all queue instances opened with this configuration.
     *
     * @param syncerRuntime the syncer runtime
     * @return this configurator for method chaining
     */
    DurabilityConfigurator syncerRuntime(AsyncRuntime syncerRuntime);

    /**
     * Sets the runtime syncing the entries to an instance shared according to the given sharing policy: one sync
     * runtime per JVM, one per thread opening queues, or one per queue instance.
     *
     * @param sharingPolicy the policy defining if and how the runtime is shared
     * @return this configurator for method chaining
     */
    DurabilityConfigurator syncerRuntime(SharingPolicy sharingPolicy);

    /**
     * Sets the supplier of the runtime syncing the entries, invoked once per queue instance when it first needs to
     * sync.
     *
     * @param syncerRuntimeSupplier the supplier of the syncer runtime
     * @return this configurator for method chaining
     */
    DurabilityConfigurator syncerRuntimeSupplier(Supplier<? extends AsyncRuntime> syncerRuntimeSupplier);

    /**
     * Configures a new runtime for every queue instance opened with this configuration, all of them using the given
     * idler. The runtimes stop automatically when their queue is closed.
     *
     * @param idler the idler used by all runtimes
     * @return this configurator for method chaining
     */
    DurabilityConfigurator syncerRuntimeUsing(Idler idler);

    /**
     * Resets all values set on this configurator, so that values are again taken from the defaults this configurator
     * was created with.
     *
     * @return this configurator for method chaining
     */
    DurabilityConfigurator reset();

    /**
     * Returns a new configurator to build a durability configuration, with values not set explicitly taken from the
     * {@link DurabilityConfig#getDefault() default durability configuration}.
     *
     * @return a new configurator
     */
    static DurabilityConfigurator configure() {
        return new DurabilityConfiguratorImpl();
    }

    /**
     * Returns a new configurator with values not set explicitly taken from the given defaults.
     *
     * @param defaults the configuration providing values not set explicitly
     * @return a new configurator
     */
    static DurabilityConfigurator configure(final DurabilityConfig defaults) {
        return new DurabilityConfiguratorImpl(defaults);
    }
}
