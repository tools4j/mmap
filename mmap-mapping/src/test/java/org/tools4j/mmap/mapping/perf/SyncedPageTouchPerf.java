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
package org.tools4j.mmap.mapping.perf;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.tools4j.mmap.core.buffer.MemoryBuffer;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;
import org.tools4j.mmap.core.unsafe.UnsafeAccess;
import org.tools4j.mmap.mapping.api.FixedMapping;
import org.tools4j.mmap.mapping.api.FixedMutableMapping;
import org.tools4j.mmap.mapping.api.Mappings;
import org.tools4j.mmap.mapping.api.MutableMapping;
import org.tools4j.mmap.mapping.api.ReadOnlyOpenMode;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.tools4j.mmap.mapping.api.ReadWriteOpenMode.READ_WRITE;

/**
 * Latency of writes and reads next to pages just synced through {@link MutableMapping#sync(long, long)}, with 0, 1,
 * 2, ... pages nearest to the appender touched after each sync, run via
 * {@code ./gradlew :mmap-mapping:perfTest --tests "org.tools4j.mmap.mapping.perf.SyncedPageTouchPerf"}, optionally
 * with {@code -Pperf.touchPages=0,1,2,4}.
 * <p>
 * Writing a page back write-protects it on Linux, so the next write to it faults on the appender's hot path. An
 * appender thread writes a record every {@value #RECORD_INTERVAL_NANOS} ns and requests a sync every
 * {@value #RECORDS_PER_SYNC} records; a syncer thread syncs up to the requested position through its own mapping of
 * the file, then touches the given number of pages from the appender's current page on, through the appender's
 * mapping or through its own; a reader thread follows the appender through a third mapping. All pages are written or
 * read once beforehand, like pages pre-touched when mapped ahead, so that only the syncs make pages cold. The file is
 * in the module's build directory, not a temporary directory, which is tmpfs on some Linux distributions.
 */
@Tag("perf")
@SuppressWarnings("JUnitTestClassNamingConvention")
class SyncedPageTouchPerf {
    private static final int RECORD_LENGTH = 104;
    private static final long RECORD_INTERVAL_NANOS = 10_000;
    private static final int RECORDS_PER_SYNC = 64;
    private static final int RECORDS = 200_000;
    private static final int WARMUP_RECORDS = 20_000;
    private static final long SLOW_NANOS = 2_000;
    private static final int FILE_SIZE = 32 * 1024 * 1024;
    private static final int PAGE_SIZE = UnsafeAccess.pageSize();
    private static final Path BASE_DIR = Path.of("build", "synced-page-touch-perf");
    private static final Path THREAD_STAT = Path.of("/proc/thread-self/stat");

    /** Through which mapping the syncer touches the pages */
    private enum Via {
        NONE, APPENDER_MAPPING, SYNCER_MAPPING
    }

    private record Scenario(int pages, Via via) {}

    @Test
    void measureSyncedPageTouch() throws Exception {
        Files.createDirectories(BASE_DIR);
        System.out.printf(Locale.ROOT, "%nSynced page touch on %s %s, file in %s (%s), page size %d, a record of %d " +
                        "bytes every %d us, a sync every %d records, slow above %d ns%n", System.getProperty("os.name"),
                System.getProperty("os.version"), BASE_DIR.toAbsolutePath(), Files.getFileStore(BASE_DIR).type(),
                PAGE_SIZE, RECORD_LENGTH, RECORD_INTERVAL_NANOS / 1000, RECORDS_PER_SYNC, SLOW_NANOS);
        System.out.printf(Locale.ROOT, "%5s %-16s | %-34s %6s | %-34s %6s | %6s %7s%n", "pages", "touched via",
                "write p50 / p99 / p99.9 / max ns", "slow", "read p50 / p99 / p99.9 / max ns", "slow", "syncs",
                "faults");
        for (final Scenario scenario : scenarios()) {
            run(scenario);
        }
        Files.deleteIfExists(BASE_DIR.resolve("file.map"));
    }

    private static List<Scenario> scenarios() {
        final List<Scenario> scenarios = new ArrayList<>();
        for (final String value : System.getProperty("perf.touchPages", "0,1,2,4").split(",")) {
            final int pages = Integer.parseInt(value.trim());
            if (pages == 0) {
                scenarios.add(new Scenario(0, Via.NONE));
            } else {
                scenarios.add(new Scenario(pages, Via.APPENDER_MAPPING));
                scenarios.add(new Scenario(pages, Via.SYNCER_MAPPING));
            }
        }
        return scenarios;
    }

    private static void run(final Scenario scenario) throws Exception {
        final File file = BASE_DIR.resolve("file.map").toFile();
        Files.deleteIfExists(file.toPath());
        try (final RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
            raf.setLength(FILE_SIZE);
        }
        try (final FixedMutableMapping appenderMapping = Mappings.fixedMutableMapping(file, READ_WRITE);
             final FixedMutableMapping syncerMapping = Mappings.fixedMutableMapping(file, READ_WRITE);
             final FixedMapping readerMapping = Mappings.fixedMapping(file, ReadOnlyOpenMode.READ_ONLY)) {
            final MutableMemoryBuffer appenderBuffer = appenderMapping.buffer();
            for (int page = 0; page < FILE_SIZE; page += PAGE_SIZE) {
                appenderBuffer.putLong(page, 0);
                syncerMapping.buffer().getLong(page);
                readerMapping.buffer().getLong(page);
            }
            final Shared shared = new Shared();
            final MutableMemoryBuffer touchBuffer = scenario.via() == Via.SYNCER_MAPPING ? syncerMapping.buffer() :
                    appenderBuffer;
            final long[] readNanos = new long[RECORDS];
            final Thread syncer = shared.start("syncer", () -> sync(shared, syncerMapping, touchBuffer,
                    scenario.pages()));
            final Thread reader = shared.start("reader", () -> read(shared, readerMapping.buffer(), readNanos));
            final long[] writeNanos = new long[RECORDS];
            final long faults;
            try {
                faults = append(shared, appenderBuffer, writeNanos);
            } finally {
                //the other threads stop once done, before the mappings are closed
                shared.done.set(true);
                syncer.join();
                reader.join();
            }
            shared.rethrowFailure();
            System.out.printf(Locale.ROOT, "%5d %-16s | %-34s %6d | %-34s %6d | %6d %7s%n", scenario.pages(),
                    scenario.via().name().toLowerCase(Locale.ROOT), percentiles(writeNanos), slow(writeNanos),
                    percentiles(readNanos), slow(readNanos), shared.syncs.get(), faults < 0 ? "n/a" : faults);
        }
    }

    /** Writes the records at their interval, requesting a sync every few, returning the write faults or -1 */
    private static long append(final Shared shared, final MutableMemoryBuffer buffer, final long[] writeNanos)
            throws IOException {
        long faultsAtWarmup = -1;
        long next = System.nanoTime();
        for (int i = 0; i < RECORDS; i++) {
            if (i == WARMUP_RECORDS) {
                faultsAtWarmup = threadFaults();
            }
            while (System.nanoTime() < next) {
                Thread.onSpinWait();
            }
            next += RECORD_INTERVAL_NANOS;
            final int position = i * RECORD_LENGTH;
            final long start = System.nanoTime();
            for (int offset = 0; offset < RECORD_LENGTH; offset += Long.BYTES) {
                buffer.putLong(position + offset, i);
            }
            writeNanos[i] = System.nanoTime() - start;
            shared.published.setRelease(position + RECORD_LENGTH);
            if ((i + 1) % RECORDS_PER_SYNC == 0) {
                shared.requested.setRelease(position + RECORD_LENGTH);
            }
        }
        return faultsAtWarmup < 0 ? -1 : threadFaults() - faultsAtWarmup;
    }

    /** Syncs up to each requested position, then touches the pages from the appender's current page on */
    private static void sync(final Shared shared,
                             final MutableMapping syncerMapping,
                             final MutableMemoryBuffer touchBuffer,
                             final int pages) {
        long synced = 0;
        while (!shared.done.get() || shared.requested.get() > synced) {
            final long requested = shared.requested.getAcquire();
            if (requested == synced) {
                Thread.onSpinWait();
                continue;
            }
            syncerMapping.sync(synced, requested - synced);
            synced = requested;
            shared.syncs.incrementAndGet();
            final long position = shared.published.getAcquire();
            final long firstPage = position - position % PAGE_SIZE;
            for (int page = 0; page < pages; page++) {
                final long pagePosition = firstPage + (long) page * PAGE_SIZE;
                if (pagePosition < FILE_SIZE) {
                    //adding 0 atomically dirties the page without losing a concurrent write of the appender
                    touchBuffer.getAndAddLong((int) pagePosition, 0);
                }
            }
        }
    }

    /** Reads every record once published, timing each */
    private static void read(final Shared shared, final MemoryBuffer buffer, final long[] readNanos) {
        long sum = 0;
        int i = 0;
        while (i < RECORDS) {
            final long end = shared.published.getAcquire();
            for (; i < RECORDS && (long) (i + 1) * RECORD_LENGTH <= end; i++) {
                final int position = i * RECORD_LENGTH;
                final long start = System.nanoTime();
                for (int offset = 0; offset < RECORD_LENGTH; offset += Long.BYTES) {
                    sum += buffer.getLong(position + offset);
                }
                readNanos[i] = System.nanoTime() - start;
            }
            if (shared.done.get() && i < RECORDS && (long) (i + 1) * RECORD_LENGTH > shared.published.get()) {
                break; //the appender failed
            }
            Thread.onSpinWait();
        }
        shared.blackhole.set(sum);
    }

    private static String percentiles(final long[] nanos) {
        final long[] sorted = Arrays.copyOfRange(nanos, WARMUP_RECORDS, RECORDS);
        Arrays.sort(sorted);
        return String.format(Locale.ROOT, "%d / %d / %d / %d", percentile(sorted, 0.5), percentile(sorted, 0.99),
                percentile(sorted, 0.999), sorted[sorted.length - 1]);
    }

    private static long percentile(final long[] sorted, final double percentile) {
        return sorted[(int) Math.min(sorted.length - 1, Math.round(percentile * sorted.length))];
    }

    private static long slow(final long[] nanos) {
        return Arrays.stream(nanos, WARMUP_RECORDS, RECORDS).filter(value -> value > SLOW_NANOS).count();
    }

    /** The minor and major faults of the current thread on Linux, -1 elsewhere */
    private static long threadFaults() throws IOException {
        if (!Files.exists(THREAD_STAT)) {
            return -1;
        }
        //fields 10 and 12, counting the fields after the command name in parentheses from 3
        final String stat = Files.readString(THREAD_STAT);
        final String[] fields = stat.substring(stat.lastIndexOf(')') + 2).split(" ");
        return Long.parseLong(fields[7]) + Long.parseLong(fields[9]);
    }

    /** State shared by the appender, syncer and reader threads */
    private static final class Shared {
        final AtomicLong published = new AtomicLong();
        final AtomicLong requested = new AtomicLong();
        final AtomicLong syncs = new AtomicLong();
        final AtomicLong blackhole = new AtomicLong();
        final AtomicBoolean done = new AtomicBoolean();
        final AtomicReference<Throwable> failure = new AtomicReference<>();

        Thread start(final String name, final Runnable task) {
            final Thread thread = new Thread(() -> {
                try {
                    task.run();
                } catch (final Throwable t) {
                    failure.compareAndSet(null, t);
                    done.set(true);
                }
            }, name);
            thread.setDaemon(true);
            thread.start();
            return thread;
        }

        void rethrowFailure() throws Exception {
            final Throwable t = failure.get();
            if (t instanceof Exception e) {
                throw e;
            }
            if (t != null) {
                throw new AssertionError(t);
            }
        }
    }
}
