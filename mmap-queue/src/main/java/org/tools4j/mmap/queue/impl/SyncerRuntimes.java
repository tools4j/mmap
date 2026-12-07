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

import org.tools4j.mmap.core.config.CoreConfigurations;
import org.tools4j.mmap.core.idle.Idler;
import org.tools4j.mmap.mapping.api.AsyncRuntime;
import org.tools4j.mmap.mapping.config.SharingPolicy;
import org.tools4j.mmap.queue.config.QueueConfigurations;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.tools4j.mmap.queue.config.QueueConfigurations.defaultSyncerRuntimeIdler;

/**
 * Creates syncer runtimes, the {@link AsyncRuntime}s syncing queue entries to disk, and provides the shared ones. They
 * are separate from the mapping runtimes, since a sync round takes milliseconds.
 */
public enum SyncerRuntimes {
    ;
    private static final AtomicInteger syncerCount = new AtomicInteger();
    //not stopped on the last de-registration, as the thread keeps serving queues opened later by the same thread
    private static final ThreadLocal<AsyncRuntime> threadLocalSyncer =
            ThreadLocal.withInitial(() -> newSyncerRuntime(defaultSyncerRuntimeIdler(), false));
    private static final Supplier<AsyncRuntime> SHARED_SYNCER_RUNTIME_SUPPLIER = SyncerRuntimes::sharedSyncerRuntime;
    private static final Supplier<AsyncRuntime> THREAD_LOCAL_SYNCER_RUNTIME_SUPPLIER = threadLocalSyncer::get;
    private static final Supplier<AsyncRuntime> NEW_SYNCER_RUNTIME_SUPPLIER = SyncerRuntimes::newSyncerRuntime;

    /**
     * Creates a new syncer runtime with the default idler, stopping after its last queue is closed.
     *
     * @return a new syncer runtime
     */
    public static AsyncRuntime newSyncerRuntime() {
        return newSyncerRuntime(defaultSyncerRuntimeIdler());
    }

    /**
     * Creates a new syncer runtime with the given idler, stopping after its last queue is closed.
     *
     * @param idler the idler of the runtime thread when it found nothing to sync
     * @return a new syncer runtime
     */
    public static AsyncRuntime newSyncerRuntime(final Idler idler) {
        return newSyncerRuntime(idler, true);
    }

    private static AsyncRuntime newSyncerRuntime(final Idler idler, final boolean autoStopOnLastDeregister) {
        return AsyncRuntime.create("syncer-" + syncerCount.incrementAndGet(), idler, autoStopOnLastDeregister,
                QueueConfigurations.defaultLifecycleListener(), CoreConfigurations.defaultErrorListener());
    }

    /**
     * Returns the syncer runtime shared by all queues of the JVM using it, created on first use and never stopped.
     *
     * @return the shared syncer runtime
     */
    public static AsyncRuntime sharedSyncerRuntime() {
        return SharedInstance.SHARED;
    }

    /**
     * Returns a supplier of syncer runtimes shared according to the given policy. The same supplier instance is returned
     * for the same sharing policy.
     *
     * @param sharingPolicy the policy defining if and how the runtimes are shared
     * @return a supplier of syncer runtimes
     */
    public static Supplier<AsyncRuntime> syncerRuntimeSupplier(final SharingPolicy sharingPolicy) {
        return switch (sharingPolicy) {
            case SHARED -> SHARED_SYNCER_RUNTIME_SUPPLIER;
            case PER_THREAD -> THREAD_LOCAL_SYNCER_RUNTIME_SUPPLIER;
            case INDIVIDUAL -> NEW_SYNCER_RUNTIME_SUPPLIER;
        };
    }

    //lazy init through nested class which is only loaded when needed
    private static final class SharedInstance {
        static final AsyncRuntime SHARED = AsyncRuntime.create("syncer-shared", defaultSyncerRuntimeIdler(), false,
                QueueConfigurations.defaultLifecycleListener(), CoreConfigurations.defaultErrorListener());
    }
}
