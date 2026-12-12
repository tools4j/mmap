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
package org.tools4j.mmap.queue.perf;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.tools4j.mmap.core.base.LifecycleListener;
import org.tools4j.mmap.core.idle.IdleMode;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.queue.api.Appender;
import org.tools4j.mmap.queue.api.DurabilityStatus;
import org.tools4j.mmap.queue.api.Queue;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.SyncMode;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Locale;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Latency of {@link Appender#sync(long, TimeUnit)} and {@link Appender#requestSync()}: the time from requesting a sync
 * after appending until the entries are durable, run via
 * {@code ./gradlew :mmap-queue:perfTest --tests "org.tools4j.mmap.queue.perf.SyncLatencyPerf"}.
 * <p>
 * Each appender thread appends one entry or a batch of entries of {@value #ENTRY_LENGTH} bytes and then waits until
 * they are durable, either through {@code sync(..)}, which waits with a back-off, or by requesting the sync and busy
 * spinning on the {@linkplain DurabilityStatus#durableIndex() durable index}. Scenarios: the syncer runtime idling
 * with back-off (the default) and busy spinning, one or two appenders, single entries and batches. The queue syncs
 * on request only and lives in the module's build directory rather than a temporary directory, which is tmpfs on
 * some Linux distributions, where syncing is meaningless.
 */
@Tag("perf")
@SuppressWarnings("JUnitTestClassNamingConvention")
class SyncLatencyPerf {
    private static final int ENTRY_LENGTH = 100;
    private static final int[] BATCHES = {1, 1000};
    private static final int[] APPENDERS = {1, 2};
    private static final IdleMode[] SYNCER_IDLE_MODES = {IdleMode.BACKOFF, IdleMode.BUSY_SPIN};
    private static final long TIMEOUT_SECONDS = 10;
    private static final byte[] ENTRY = new byte[ENTRY_LENGTH];
    private static final Path BASE_DIR = Path.of("build", "sync-latency-perf");

    @Test
    void measureSyncLatency() throws Exception {
        System.out.printf(Locale.ROOT, "%nSync latency of %s %s, queue in %s (%s)%n", System.getProperty("os.name"),
                System.getProperty("os.version"), BASE_DIR.toAbsolutePath(), fileStoreType());
        System.out.printf(Locale.ROOT, "%-9s %5s %9s %4s | %9s %9s %9s %9s %9s | %12s %9s%n", "syncer", "batch",
                "appenders", "wait", "p50 us", "p90 us", "p99 us", "max us", "mean us", "entries/s", "MB/s");
        for (final IdleMode idleMode : SYNCER_IDLE_MODES) {
            for (final int batch : BATCHES) {
                for (final boolean spin : new boolean[]{false, true}) {
                    for (final int appenders : APPENDERS) {
                        run(idleMode, batch, spin, appenders);
                    }
                }
            }
        }
        delete(BASE_DIR);
    }

    private static String fileStoreType() throws IOException {
        Files.createDirectories(BASE_DIR);
        return Files.getFileStore(BASE_DIR).type();
    }

    private static void run(final IdleMode idleMode, final int batch, final boolean spin, final int appenders)
            throws Exception {
        final int iterations = batch == 1 ? 3000 : 300;
        final int warmup = iterations / 10;
        final File dir = BASE_DIR.resolve("queue").toFile();
        delete(dir.toPath());
        final QueueConfig config = QueueConfig.configure()
                .syncMode(SyncMode.ON)
                .durabilityConfig(durability -> durability
                        .syncInterval(0, TimeUnit.SECONDS)
                        .syncerRuntimeUsing(idleMode.idler()))
                .lifecycleListener(LifecycleListener.NO_OP)
                .toImmutableQueueConfig();
        final long[][] latencies = new long[appenders][iterations];
        final Throwable[] errors = new Throwable[appenders];
        final long start;
        final long end;
        try (final Queue queue = Queue.open(dir, OpenMode.CREATE, config)) {
            final CyclicBarrier barrier = new CyclicBarrier(appenders);
            final Thread[] threads = new Thread[appenders];
            for (int t = 0; t < appenders; t++) {
                final int thread = t;
                threads[t] = new Thread(() -> {
                    try (final Appender appender = queue.createAppender()) {
                        barrier.await();
                        for (int i = -warmup; i < iterations; i++) {
                            final long latency = appendAndSync(appender, batch, spin);
                            if (i >= 0) {
                                latencies[thread][i] = latency;
                            }
                        }
                    } catch (final Throwable e) {
                        errors[thread] = e;
                    }
                }, "appender-" + t);
            }
            start = System.nanoTime();
            for (final Thread thread : threads) {
                thread.start();
            }
            for (final Thread thread : threads) {
                thread.join();
            }
            end = System.nanoTime();
        }
        delete(dir.toPath());
        for (final Throwable error : errors) {
            if (error != null) {
                throw new AssertionError("Appender failed", error);
            }
        }
        print(idleMode, batch, spin, appenders, latencies, end - start, (long) appenders * (warmup + iterations) * batch);
    }

    /** Appends the batch and returns the nanoseconds until it is durable */
    private static long appendAndSync(final Appender appender, final int batch, final boolean spin) {
        long last = 0;
        for (int e = 0; e < batch; e++) {
            last = appender.append(ENTRY);
        }
        final long start = System.nanoTime();
        if (spin) {
            final DurabilityStatus status = appender.durability();
            appender.requestSync();
            final long deadline = start + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
            while (status.durableIndex() < last) {
                if (System.nanoTime() - deadline > 0) {
                    throw new IllegalStateException("Not durable within " + TIMEOUT_SECONDS + " s");
                }
                Thread.onSpinWait();
            }
        } else if (appender.sync(TIMEOUT_SECONDS, TimeUnit.SECONDS) < last) {
            throw new IllegalStateException("Not durable within " + TIMEOUT_SECONDS + " s");
        }
        return System.nanoTime() - start;
    }

    private static void print(final IdleMode idleMode, final int batch, final boolean spin, final int appenders,
                              final long[][] latencies, final long elapsedNanos, final long entries) {
        final long[] all = Arrays.stream(latencies).flatMapToLong(Arrays::stream).sorted().toArray();
        final double seconds = elapsedNanos / 1e9;
        System.out.printf(Locale.ROOT, "%-9s %5d %9d %4s | %9.1f %9.1f %9.1f %9.1f %9.1f | %,12.0f %9.1f%n",
                idleMode, batch, appenders, spin ? "spin" : "sync",
                percentile(all, 50) / 1e3, percentile(all, 90) / 1e3, percentile(all, 99) / 1e3,
                all[all.length - 1] / 1e3, Arrays.stream(all).average().orElseThrow() / 1e3,
                entries / seconds, entries * (double) (ENTRY_LENGTH + 8) / seconds / 1e6);
    }

    private static long percentile(final long[] sorted, final double percentile) {
        return sorted[(int) Math.min(sorted.length - 1, Math.ceil(percentile / 100 * sorted.length) - 1)];
    }

    private static void delete(final Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        try (final Stream<Path> paths = Files.walk(path)) {
            paths.sorted(Comparator.reverseOrder()).forEach(SyncLatencyPerf::deleteFile);
        }
    }

    private static void deleteFile(final Path path) {
        try {
            Files.delete(path);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
