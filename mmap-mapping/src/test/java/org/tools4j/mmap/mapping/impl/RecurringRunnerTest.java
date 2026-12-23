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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tools4j.mmap.core.base.Describable;
import org.tools4j.mmap.core.base.ErrorListener;
import org.tools4j.mmap.mapping.api.AsyncRuntime;
import org.tools4j.mmap.mapping.api.AsyncRuntime.Recurring;
import org.tools4j.mmap.mapping.impl.RecurringRunner.StoppableRecurring;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit test for {@link RecurringRunner} and {@link RecurringRunnerImpl}.
 */
class RecurringRunnerTest {
    private static final long GENEROUS_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(10);
    private static final long SHORT_TIMEOUT_NANOS = TimeUnit.MILLISECONDS.toNanos(100);
    private static final Describable SOURCE = sb -> sb.append("RecurringRunnerTest");

    private final List<String> errors = new CopyOnWriteArrayList<>();
    private final ErrorListener errorListener = new ErrorListener() {
        @Override
        public void onError(final Describable source, final String message, final Throwable error) {
            errors.add(message);
        }
    };
    private final AtomicBoolean runtimeRunning = new AtomicBoolean(true);
    private final AsyncRuntime runtime = mock(AsyncRuntime.class);
    private final AtomicReference<Recurring> registered = new AtomicReference<>();
    private final Task task = new Task();
    private Thread runtimeThread;

    @BeforeEach
    void captureRegistration() {
        doAnswer(invocation -> {
            registered.set(invocation.getArgument(0));
            return null;
        }).when(runtime).register(any());
        when(runtime.isRunning()).thenAnswer(invocation -> runtimeRunning.get());
    }

    @AfterEach
    void stopRuntimeThread() throws InterruptedException {
        runtimeRunning.set(false);
        if (runtimeThread != null) {
            runtimeThread.join(TimeUnit.NANOSECONDS.toMillis(GENEROUS_TIMEOUT_NANOS));
        }
    }

    @Test
    void registersOnStartAndExecutesTheTaskWhileRunning() {
        final RecurringRunner runner = start(GENEROUS_TIMEOUT_NANOS, false);
        assertEquals(1, registered.get().execute());
        assertEquals(1, task.executions.get());
        assertFalse(runner.isStopped());
        assertNull(runner.failure());
    }

    @Test
    void finishesThePendingWorkAndTerminatesWhenStoppedGracefully() {
        task.pending.set(3);
        final RecurringRunner runner = start(GENEROUS_TIMEOUT_NANOS, false);
        startRuntimeThread(runner);
        assertTrue(runner.stop());
        assertTrue(runner.isStopped());
        assertEquals(0, task.pending.get());
        assertEquals(1, task.terminations.get());
        verify(runtime).deregister(registered.get());
        assertEquals(List.of(), errors);
    }

    @Test
    void terminatesOnceFinishingTimedOut() {
        task.pending.set(Integer.MAX_VALUE);
        final long gracefulNanos = SHORT_TIMEOUT_NANOS - SHORT_TIMEOUT_NANOS / 5;
        final AtomicLong nanos = new AtomicLong();
        final AtomicLong stopStart = new AtomicLong(-1);
        final RecurringRunner runner = new RecurringRunnerImpl(runtime, task, SHORT_TIMEOUT_NANOS, false, SOURCE,
                errorListener, () -> {
                    final long now = nanos.get();
                    stopStart.compareAndSet(-1, now);
                    return now;
                });
        //time passes with the executions once stopping started, and stands still once finishing timed out, so that
        //stopping is independent of how the threads are scheduled
        startRuntimeThread(runner, () -> {
            final long start = stopStart.get();
            if (start >= 0 && nanos.get() - start < gracefulNanos) {
                nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(1));
            }
        });
        assertTimeoutPreemptively(Duration.ofNanos(GENEROUS_TIMEOUT_NANOS), () -> assertTrue(runner.stop()));
        assertTrue(runner.isStopped());
        assertEquals(1, task.terminations.get());
        assertEquals(List.of("Recurring task did not stop gracefully, stopping it immediately"), errors);
    }

    @Test
    void returnsWhenStoppingTimedOutAndStopsAtTheNextExecution() {
        final RecurringRunner runner = start(SHORT_TIMEOUT_NANOS, false);
        assertFalse(runner.stop());
        assertFalse(runner.isStopped());
        assertEquals(List.of("Recurring task did not stop gracefully, stopping it immediately",
                "Recurring task did not stop within the timeout"), errors);
        registered.get().execute();
        assertTrue(runner.isStopped());
        assertEquals(0, task.finishes.get());
        assertEquals(1, task.terminations.get());
    }

    @Test
    void runsTheStepsOnTheCallingThreadOnceTheRuntimeStopped() {
        task.pending.set(2);
        runtimeRunning.set(false);
        final RecurringRunner runner = start(GENEROUS_TIMEOUT_NANOS, false);
        assertTrue(runner.stop());
        assertSame(Thread.currentThread(), task.finishingThread.get());
        assertEquals(0, task.pending.get());
        assertEquals(1, task.terminations.get());
        assertEquals(List.of(), errors);
    }

    @Test
    void terminatesAndStopsWhenFinishingFails() {
        task.finishError = new IllegalStateException("test failure");
        runtimeRunning.set(false);
        final RecurringRunner runner = start(GENEROUS_TIMEOUT_NANOS, false);
        assertTrue(runner.stop());
        assertTrue(runner.isStopped());
        assertNull(runner.failure());
        assertEquals(1, task.terminations.get());
        assertEquals(List.of("Recurring task failed while finishing"), errors);
    }

    @Test
    void stopsWhenTerminatingFails() {
        task.terminateError = new IllegalStateException("test failure");
        runtimeRunning.set(false);
        final RecurringRunner runner = start(GENEROUS_TIMEOUT_NANOS, false);
        assertTrue(runner.stop());
        assertTrue(runner.isStopped());
        verify(runtime).deregister(registered.get());
        assertEquals(List.of("Recurring task failed while terminating"), errors);
    }

    @Test
    void abortsAfterAnErrorIfRequested() {
        final Error failure = new AssertionError("test failure");
        task.executeError = failure;
        final RecurringRunner runner = start(GENEROUS_TIMEOUT_NANOS, true);
        assertEquals(0, registered.get().execute());
        assertTrue(runner.isStopped());
        assertSame(failure, runner.failure());
        assertEquals(0, task.finishes.get());
        assertEquals(1, task.terminations.get());
        verify(runtime).deregister(registered.get());
        assertEquals(List.of("Recurring task aborted after an error"), errors);
        assertTrue(runner.stop());
    }

    @Test
    void leavesErrorsToTheRuntimeUnlessAborting() {
        final IllegalStateException failure = new IllegalStateException("test failure");
        task.executeError = failure;
        final RecurringRunner runner = start(GENEROUS_TIMEOUT_NANOS, false);
        assertSame(failure, assertThrows(IllegalStateException.class, () -> registered.get().execute()));
        assertFalse(runner.isStopped());
        assertNull(runner.failure());
        verify(runtime, never()).deregister(any());
        assertEquals(List.of(), errors);
    }

    @Test
    void doesNotWaitIfStoppingWasRequestedBefore() {
        final RecurringRunner runner = start(SHORT_TIMEOUT_NANOS, false);
        assertFalse(runner.stop());
        errors.clear();
        assertFalse(runner.stop());
        registered.get().execute();
        assertTrue(runner.stop());
        assertEquals(List.of(), errors);
    }

    private RecurringRunner start(final long timeoutNanos, final boolean abortOnError) {
        return RecurringRunner.start(runtime, task, timeoutNanos, abortOnError, SOURCE, errorListener);
    }

    /** Executes the registered task on a runtime thread until it stopped, as the runtime would */
    private void startRuntimeThread(final RecurringRunner runner) {
        startRuntimeThread(runner, () -> {});
    }

    /** Executes the registered task as above, running the given action before each execution */
    private void startRuntimeThread(final RecurringRunner runner, final Runnable beforeExecution) {
        final Recurring execution = registered.get();
        runtimeThread = new Thread(() -> {
            while (runtimeRunning.get() && !runner.isStopped()) {
                beforeExecution.run();
                execution.execute();
                Thread.onSpinWait();
            }
        }, "runtime");
        runtimeThread.setDaemon(true);
        runtimeThread.start();
    }

    private static final class Task implements StoppableRecurring {
        final AtomicInteger executions = new AtomicInteger();
        final AtomicInteger pending = new AtomicInteger();
        final AtomicInteger finishes = new AtomicInteger();
        final AtomicInteger terminations = new AtomicInteger();
        final AtomicReference<Thread> finishingThread = new AtomicReference<>();
        volatile Throwable executeError;
        volatile RuntimeException finishError;
        volatile RuntimeException terminateError;

        @Override
        public int execute() {
            executions.incrementAndGet();
            final Throwable error = executeError;
            if (error instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            if (error instanceof Error err) {
                throw err;
            }
            return 1;
        }

        @Override
        public boolean finish() {
            finishes.incrementAndGet();
            finishingThread.set(Thread.currentThread());
            if (finishError != null) {
                throw finishError;
            }
            return pending.get() == 0 || pending.decrementAndGet() == 0;
        }

        @Override
        public void terminate() {
            terminations.incrementAndGet();
            if (terminateError != null) {
                throw terminateError;
            }
        }
    }
}
