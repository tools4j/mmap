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
package org.tools4j.mmap.core.logging;

import org.tools4j.mmap.core.base.Describable;
import org.tools4j.mmap.core.base.NanoClock;

import java.util.Arrays;
import java.util.Objects;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.core.internal.Validations.validateNonNegative;

/**
 * Passes errors to an {@link ErrorLog}, but suppresses repetitions of recently logged errors so that an error
 * occurring on every invocation of a busy loop does not flood the log; for instance behind an
 * {@link org.tools4j.mmap.core.base.ErrorListener ErrorListener}, as in {@link LoggingErrorListener}.
 * <p>
 * An error repeats a recent one if it has the same source (the same instance) and message, and a throwable with the
 * same class, message, stack trace and causes. A repeated error is logged again at most once per repeat interval,
 * with the number of repetitions since it was last logged. The throttle remembers a few recent errors; repetitions
 * of an error it forgets for a new one are logged when it is forgotten.
 * <p>
 * Allocates a record per error that is not a repetition, which is acceptable as it happens on error paths only.
 * <p>
 * <b>Note:</b> This class is <b>not</b> thread safe: use one throttle per thread, for instance through a
 * {@link ThreadLocal}.
 */
public final class ErrorLogThrottle {
    /** The default repeat interval, 10 seconds */
    public static final long DEFAULT_REPEAT_INTERVAL_NANOS = 10_000_000_000L;
    static final int RECENT_ERRORS = 8;

    /**
     * Log for errors passed through the throttle.
     */
    @FunctionalInterface
    public interface ErrorLog {
        /**
         * Logs an error.
         *
         * @param source      the object where the error occurred
         * @param message     the error message
         * @param error       the error
         * @param repetitions zero when the error is logged for the first time, and otherwise the number of
         *                    repetitions since it was last logged
         */
        void log(Describable source, String message, Throwable error, long repetitions);
    }

    private final ErrorLog log;
    private final NanoClock clock;
    private final long repeatIntervalNanos;
    private final RecentError[] recentErrors = new RecentError[RECENT_ERRORS];
    private int nextIndex;

    private static final class RecentError {
        final Describable source;
        final String message;
        final Throwable error;
        long loggedTime;
        long repetitions;

        RecentError(final Describable source, final String message, final Throwable error, final long loggedTime) {
            this.source = source;
            this.message = message;
            this.error = error;
            this.loggedTime = loggedTime;
        }

        boolean matches(final Describable source, final String message, final Throwable error) {
            return this.source == source && this.message.equals(message) && equalThrowables(this.error, error);
        }
    }

    /**
     * Creates a throttle with the {@link #DEFAULT_REPEAT_INTERVAL_NANOS default repeat interval}.
     *
     * @param log the log of the errors passed through the throttle
     */
    public ErrorLogThrottle(final ErrorLog log) {
        this(log, DEFAULT_REPEAT_INTERVAL_NANOS);
    }

    /**
     * Creates a throttle with the given repeat interval.
     *
     * @param log                 the log of the errors passed through the throttle
     * @param repeatIntervalNanos the interval in nanoseconds at which a repeated error is logged again at most, zero to
     *                            log every repetition
     * @throws IllegalArgumentException if the repeat interval is negative
     */
    public ErrorLogThrottle(final ErrorLog log, final long repeatIntervalNanos) {
        this(log, NanoClock.SYSTEM, repeatIntervalNanos);
    }

    /**
     * Creates a throttle with the given clock and repeat interval.
     *
     * @param log                 the log of the errors passed through the throttle
     * @param clock               the clock measuring the repeat interval
     * @param repeatIntervalNanos the interval in nanoseconds at which a repeated error is logged again at most, zero to
     *                            log every repetition
     * @throws IllegalArgumentException if the repeat interval is negative
     */
    public ErrorLogThrottle(final ErrorLog log, final NanoClock clock, final long repeatIntervalNanos) {
        validateNonNegative("Repeat interval", repeatIntervalNanos);
        this.log = requireNonNull(log);
        this.clock = requireNonNull(clock);
        this.repeatIntervalNanos = repeatIntervalNanos;
    }

    /**
     * Logs the error unless it repeats a recently logged error, see class documentation.
     *
     * @param source  the object where the error occurred
     * @param message the error message
     * @param error   the error
     */
    public void error(final Describable source, final String message, final Throwable error) {
        final long time = clock.nanoTime();
        final RecentError recent = find(source, message, error);
        if (recent == null) {
            final RecentError evicted = recentErrors[nextIndex];
            if (evicted != null && evicted.repetitions > 0) {
                logRepetitions(evicted);
            }
            recentErrors[nextIndex] = new RecentError(source, message, error, time);
            nextIndex = (nextIndex + 1) % RECENT_ERRORS;
            log.log(source, message, error, 0);
            return;
        }
        recent.repetitions++;
        if (time - recent.loggedTime >= repeatIntervalNanos) {
            logRepetitions(recent);
            recent.loggedTime = time;
        }
    }

    private void logRepetitions(final RecentError recent) {
        log.log(recent.source, recent.message, recent.error, recent.repetitions);
        recent.repetitions = 0;
    }

    private RecentError find(final Describable source, final String message, final Throwable error) {
        for (final RecentError recent : recentErrors) {
            if (recent != null && recent.matches(source, message, error)) {
                return recent;
            }
        }
        return null;
    }

    static boolean equalThrowables(Throwable a, Throwable b) {
        while (a != b) {
            if (a == null || b == null || a.getClass() != b.getClass() ||
                    !Objects.equals(a.getMessage(), b.getMessage()) ||
                    !Arrays.equals(a.getStackTrace(), b.getStackTrace())) {
                return false;
            }
            a = a.getCause();
            b = b.getCause();
        }
        return true;
    }
}
