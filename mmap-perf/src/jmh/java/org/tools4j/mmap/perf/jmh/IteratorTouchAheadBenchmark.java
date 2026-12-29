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
package org.tools4j.mmap.perf.jmh;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.mapping.config.MappingConfigurations;
import org.tools4j.mmap.mapping.config.TouchAheadMode;
import org.tools4j.mmap.queue.api.Appender;
import org.tools4j.mmap.queue.api.Entry;
import org.tools4j.mmap.queue.api.EntryIterator;
import org.tools4j.mmap.queue.api.IterableContext;
import org.tools4j.mmap.queue.api.Queue;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.SyncMode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Iterator;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * The time to read the next entry of a queue through an entry iterator, forward and backward, with each touch-ahead
 * mode, so that the page faults touching ahead saves show in the tail percentiles: 10M entries of 100 bytes or 3M of
 * 1000 bytes, about 1.2 and 3 GB like {@code perf-baseline.sh}'s latency and length-1000 scenarios, written before
 * each trial (in the page cache then, so that it measures the faults of new mappings, not disk reads) without syncing,
 * then read by a read-only queue, restarting at the other end, with some {@code work} between entries so that the
 * mapping runtime thread can keep up. The queue is in {@code java.io.tmpdir}, on disk or e.g. on {@code /dev/shm}.
 * On Linux, the minor and major page faults of the reading thread per thousand entries are printed after each trial.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.SampleTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
@Fork(value = 1, jvmArgsAppend = {"--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
        "--enable-native-access=ALL-UNNAMED"})
public class IteratorTouchAheadBenchmark {
    private static final Path THREAD_STAT = Path.of("/proc/thread-self/stat");

    /** The direction the entries are read in */
    public enum Direction {
        FORWARD,
        BACKWARD
    }

    /** The entry length in bytes, 10M entries of 100 bytes, 3M of other lengths */
    @Param({"100", "1000"})
    public int length;

    @Param
    public Direction direction;

    @Param({"OFF", "ADAPTIVE", "REGION"})
    public TouchAheadMode touchAhead;

    /** Blackhole tokens of work between entries, giving the mapping thread time to map and touch ahead */
    @Param({"200"})
    public int work;

    private Path directory;
    private Queue queue;
    private EntryIterator entryIterator;
    private IterableContext context;
    private Iterator<Entry> entries;
    private long entriesRead;
    private long[] faultsAtIteration;
    private final long[] faults = new long[2];

    @Setup(Level.Trial)
    public void setup() throws IOException {
        directory = Files.createTempDirectory("iterator-touch-ahead");
        final long count = length == 100 ? 10_000_000 : 3_000_000;
        try (Queue writing = Queue.open(directory.toFile(), OpenMode.CREATE, config());
             Appender appender = writing.createAppender()) {
            final byte[] data = new byte[length];
            for (long i = 0; i < count; i++) {
                appender.append(data);
            }
        }
        System.setProperty(MappingConfigurations.TOUCH_AHEAD_PROPERTY, touchAhead.name());
        queue = Queue.open(directory.toFile(), OpenMode.READ_ONLY, config());
        entryIterator = queue.createEntryIterator();
        restart();
    }

    private static QueueConfig config() {
        return QueueConfig.configure().syncMode(SyncMode.OFF);
    }

    private void restart() {
        if (context != null) {
            context.close();
        }
        context = direction == Direction.FORWARD ? entryIterator.readingFromFirst() :
                entryIterator.readingFromLast().backward();
        entries = context.iterator();
    }

    @Setup(Level.Iteration)
    public void startCounting() throws IOException {
        faultsAtIteration = threadFaults();
    }

    @TearDown(Level.Iteration)
    public void count() throws IOException {
        final long[] now = threadFaults();
        if (now != null && faultsAtIteration != null) {
            faults[0] += now[0] - faultsAtIteration[0];
            faults[1] += now[1] - faultsAtIteration[1];
        }
    }

    /** The minor and major faults of the current thread, null if unknown */
    private static long[] threadFaults() throws IOException {
        if (!Files.isReadable(THREAD_STAT)) {
            return null;
        }
        final String stat = Files.readString(THREAD_STAT);
        //fields after the command in parentheses, from the state (field 3): minflt is field 10, majflt field 12
        final String[] fields = stat.substring(stat.lastIndexOf(')') + 2).split(" ");
        return new long[] {Long.parseLong(fields[7]), Long.parseLong(fields[9])};
    }

    @TearDown(Level.Trial)
    public void tearDown() throws IOException {
        if (faultsAtIteration != null && entriesRead > 0) {
            System.out.printf("%nfaults per 1000 entries (length=%d, direction=%s, touchAhead=%s): minor %.2f, " +
                    "major %.2f%n", length, direction, touchAhead, 1000.0 * faults[0] / entriesRead,
                    1000.0 * faults[1] / entriesRead);
        }
        context.close();
        entryIterator.close();
        queue.close();
        try (Stream<Path> paths = Files.walk(directory)) {
            for (final Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }

    @Benchmark
    public long readNext() {
        if (!entries.hasNext()) {
            restart();
        }
        final Entry entry = entries.next();
        entriesRead++;
        Blackhole.consumeCPU(work);
        return entry.buffer().getLong(0);
    }
}
