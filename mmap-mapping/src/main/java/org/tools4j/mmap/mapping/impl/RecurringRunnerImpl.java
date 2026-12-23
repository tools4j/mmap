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
package org.tools4j.mmap.mapping.impl;

import org.tools4j.mmap.core.base.Describable;
import org.tools4j.mmap.core.base.ErrorListener;
import org.tools4j.mmap.core.base.NanoClock;
import org.tools4j.mmap.core.idle.Idler;
import org.tools4j.mmap.mapping.api.AsyncRuntime;
import org.tools4j.mmap.mapping.api.AsyncRuntime.Recurring;

import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.core.internal.SystemProperties.formatDurationNanos;

/**
 * The implementation of {@link RecurringRunner}, created by {@link RecurringRunner#start}: one phase as the
 * synchronization point, set by the stopping thread and by the steps; the failure is published by setting the phase.
 */
final class RecurringRunnerImpl implements RecurringRunner {

    private enum Phase {RUNNING, STOP_GRACEFULLY, STOP_IMMEDIATELY, STOPPED}
    private final AsyncRuntime runtime;
    private final StoppableRecurring task;
    private final long timeoutNanos;
    private final boolean abortOnError;
    private final Describable source;
    private final ErrorListener errorListener;
    private final NanoClock clock;
    /** Registered rather than this, so that execute() is not exposed; allocated once */
    private final Recurring execution = this::execute;
    private final AtomicReference<Phase> phase = new AtomicReference<>(Phase.RUNNING);
    /** Written before the phase is set to stopped */
    private volatile Throwable failure;

    /** Registers last, which publishes the runner to the runtime thread with all its fields assigned */
    RecurringRunnerImpl(final AsyncRuntime runtime,
                        final StoppableRecurring task,
                        final long timeoutNanos,
                        final boolean abortOnError,
                        final Describable source,
                        final ErrorListener errorListener,
                        final NanoClock clock) {
        this.runtime = requireNonNull(runtime);
        this.task = requireNonNull(task);
        this.timeoutNanos = timeoutNanos;
        this.abortOnError = abortOnError;
        this.source = requireNonNull(source);
        this.errorListener = requireNonNull(errorListener);
        this.clock = requireNonNull(clock);
        runtime.register(execution);
    }

    @Override
    public boolean isStopped() {
        return phase.get() == Phase.STOPPED;
    }

    @Override
    public Throwable failure() {
        return isStopped() ? failure : null;
    }

    @Override
    public boolean stop() {
        if (phase.compareAndSet(Phase.RUNNING, Phase.STOP_GRACEFULLY)) {
            return stopAndWait();
        }
        return isStopped();
    }

    private int execute() {
        final Phase current = phase.get();
        if (current == Phase.RUNNING) {
            return abortOnError ? executeOrAbort() : task.execute();
        }
        if (current == Phase.STOPPED) {
            return 0;
        }
        stoppingStep(current == Phase.STOP_IMMEDIATELY);
        return 1;
    }

    /** Executes the task, terminating it and stopping if it throws, also an error */
    private int executeOrAbort() {
        try {
            return task.execute();
        } catch (final Throwable t) {
            errorListener.onError(source, "Recurring task aborted after an error", t);
            failure = t;
            terminateAndStop();
            return 0;
        }
    }

    /**
     * Runs one step of stopping: finishing the pending work unless stopping immediately, and terminating once it
     * is finished, or right away
     */
    private void stoppingStep(final boolean immediately) {
        if (!immediately) {
            try {
                if (!task.finish()) {
                    return;
                }
            } catch (final Throwable t) {
                errorListener.onError(source, "Recurring task failed while finishing", t);
            }
        }
        terminateAndStop();
    }

    private void terminateAndStop() {
        try {
            task.terminate();
        } catch (final Throwable t) {
            errorListener.onError(source, "Recurring task failed while terminating", t);
        }
        stopped();
    }

    /** Deregisters, before stopping, so that a task stopped is no longer executed */
    private void stopped() {
        try {
            runtime.deregister(execution);
        } finally {
            phase.set(Phase.STOPPED);
        }
    }

    private boolean stopAndWait() {
        final long start = clock.nanoTime();
        final long gracefulNanos = timeoutNanos - timeoutNanos / 5;
        final Idler idler = Idler.backoff();
        int idleCount = 0;
        Phase current;
        while ((current = phase.get()) != Phase.STOPPED) {
            final long elapsed = clock.nanoTime() - start;
            if (current == Phase.STOP_GRACEFULLY && elapsed >= gracefulNanos
                    && phase.compareAndSet(Phase.STOP_GRACEFULLY, Phase.STOP_IMMEDIATELY)) {
                current = Phase.STOP_IMMEDIATELY;
                errorListener.onError(source, "Recurring task did not stop gracefully, stopping it immediately",
                        timeout("Recurring task did not stop gracefully within ", gracefulNanos));
            }
            //NOTE: the runtime sets its stopped state after its last execute, so the steps never run concurrently
            final boolean stepped = !runtime.isRunning();
            if (stepped) {
                stoppingStep(current == Phase.STOP_IMMEDIATELY);
            }
            if (isStopped()) {
                return true;
            }
            //NOTE: elapsed was taken before the step, so the task gets a step after stopping immediately
            if (elapsed >= timeoutNanos) {
                errorListener.onError(source, "Recurring task did not stop within the timeout",
                        timeout("Recurring task did not stop within ", timeoutNanos));
                return false;
            }
            idleCount = stepped ? 0 : idler.idle(idleCount);
        }
        return true;
    }

    private static TimeoutException timeout(final String message, final long nanos) {
        return new TimeoutException(message + formatDurationNanos(nanos));
    }

    @Override
    public StringBuilder describeTo(final StringBuilder sb) {
        return sb.append("RecurringRunnerImpl")
                .append(":phase=").append(phase.get())
                .append("|task=").append(task);
    }

    @Override
    public String toString() {
        return Describable.describe(this);
    }
}
