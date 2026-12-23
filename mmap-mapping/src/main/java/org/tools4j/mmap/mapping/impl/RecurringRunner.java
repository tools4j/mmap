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
import org.tools4j.mmap.mapping.api.AsyncRuntime;
import org.tools4j.mmap.mapping.api.AsyncRuntime.Recurring;

/**
 * Runs a {@link StoppableRecurring} task on a runtime from its {@linkplain #start start} until it is stopped within a
 * timeout: gracefully during the first four fifths, finishing the pending work of the task, then immediately. The
 * runner deregisters the task once it has terminated, also after it was aborted.
 */
public interface RecurringRunner extends Describable {
    /**
     * A recurring task that finishes its pending work in steps once it is stopped gracefully, and then terminates. The
     * steps run on the runtime thread, or on the stopping thread once the runtime has stopped, never concurrently.
     * <p>
     * The runner describes its task, so the task must not describe its runner.
     */
    interface StoppableRecurring extends Recurring {
        /**
         * Runs one step of finishing the pending work while the task is stopped gracefully.
         *
         * @return true once the pending work is finished, false if more steps are needed
         */
        boolean finish();

        /**
         * Releases the resources of the task, as its last step: once its pending work is finished, or right away when
         * it is stopped immediately or aborted after an error, also if finishing failed. Called once.
         */
        default void terminate() {}
    }

    /**
     * Starts running the given task on the given runtime, registering it. Allocates the runner and its registration.
     *
     * @param runtime       the runtime executing the task
     * @param task          the task to run and terminate
     * @param timeoutNanos  the timeout for stopping, gracefully during the first four fifths, then immediately
     * @param abortOnError  true to stop the task after an error thrown by its execution, false to leave the error to
     *                      the runtime and keep the task running
     * @param source        the source of the errors reported
     * @param errorListener the listener for errors and timeouts while stopping, and errors aborting the task
     * @return the runner of the task
     * @throws RuntimeException if registering with the runtime fails, for instance as it was stopped
     */
    static RecurringRunner start(final AsyncRuntime runtime,
                                 final StoppableRecurring task,
                                 final long timeoutNanos,
                                 final boolean abortOnError,
                                 final Describable source,
                                 final ErrorListener errorListener) {
        return new RecurringRunnerImpl(runtime, task, timeoutNanos, abortOnError, source, errorListener,
                NanoClock.SYSTEM);
    }

    /** @return true once the task has stopped and deregistered */
    boolean isStopped();

    /** @return the error that aborted the task once it has stopped, null unless it was aborted after an error */
    Throwable failure();

    /**
     * Stops the task within the timeout, gracefully first, and waits for it with a back-off; once the runtime has
     * stopped, the calling thread runs the stopping steps itself. Does not wait if stopping was requested before.
     * <p>
     * After a timeout, the task stays registered: it runs no more work, and terminates and deregisters at its next
     * execution. It is not deregistered right away, as an execution may still be running, which terminating
     * concurrently would break.
     *
     * @return true if the task has stopped, false if the timeout elapsed first
     */
    boolean stop();
}
