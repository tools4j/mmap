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

import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Spike for mirror mapping: the cost of moving a window to the next region, mapping it as today, one mapping of the
 * region plus a 64 KB overlap, or as a mirror window, a reserved span of two regions with the region and the next one
 * mapped over its halves, the next one from a second file after the last region of the first, as with rolling files;
 * then unmapping the previous window. Touches nothing, the region, or the whole window after mapping it, reading a
 * long per page. On Linux, the minor and major page faults per crossing are printed after each trial. Through
 * {@code mmap} and {@code munmap} directly, on Linux and macOS, in {@code java.io.tmpdir}.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 1, jvmArgsAppend = "--enable-native-access=ALL-UNNAMED")
public class MirrorMappingBenchmark {
    private static final int OVERLAP_SIZE = 64 * 1024;
    private static final int REGIONS = 8;//of the first file, a power of two; the second file has one
    private static final Path THREAD_STAT = Path.of("/proc/thread-self/stat");

    /** How a window is mapped. */
    public enum Variant {
        /** One mapping of the region and the overlap, as today */
        SINGLE,
        /** A reserved span of two regions, the region and the next one mapped over its halves */
        MIRROR
    }

    /** What is touched after mapping a window. */
    public enum Touch {
        /** Nothing, the cost of the system calls only */
        NONE,
        /** Every page of the region, as touching ahead does before the position gets there */
        REGION,
        /** Every page of the window, the overlap or the next region included: the most pages faulted again */
        WINDOW
    }

    @Param({"SINGLE", "MIRROR"})
    public Variant variant;

    @Param({"65536", "2097152"})
    public int regionSize;

    @Param({"NONE", "REGION", "WINDOW"})
    public Touch touch;

    private Path directory;
    private int first;
    private int second;
    private int region = -1;
    private long window;
    private long crossings;
    private long[] faultsAtIteration;
    private final long[] faults = new long[2];

    @Setup(Level.Trial)
    public void setup() throws IOException {
        directory = Files.createTempDirectory("mirror-mapping");
        final long firstLength = (long) REGIONS * regionSize + (variant == Variant.SINGLE ? OVERLAP_SIZE : 0);
        first = Posix.open(file("first.map", firstLength));
        second = Posix.open(file("second.map", regionSize));
        if (variant == Variant.MIRROR) {
            checkMirrorWindow();
        }
        window = map(0);
        region = 0;
    }

    /** Creates the file filled with data, so that its pages are in the page cache, not holes */
    private Path file(final String name, final long length) throws IOException {
        final Path file = directory.resolve(name);
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "rw");
             FileChannel channel = raf.getChannel()) {
            final ByteBuffer data = ByteBuffer.allocate(64 * 1024);
            for (long position = 0; position < length; position += data.capacity()) {
                data.clear().limit((int) Math.min(data.capacity(), length - position));
                for (int i = 0; i < data.limit(); i++) {
                    data.put(i, (byte) (position + i));
                }
                while (data.hasRemaining()) {
                    channel.write(data, position + data.position());
                }
            }
        }
        return file;
    }

    /** Checks that the window of the last region continues into the second file, reading and writing */
    private void checkMirrorWindow() throws IOException {
        final long lastRegion = REGIONS - 1;
        final long address = mapMirror(lastRegion);
        try {
            final MemorySegment segment = MemorySegment.ofAddress(address).reinterpret(2L * regionSize);
            for (int i = regionSize - 8; i < regionSize + 8; i++) {
                final byte expected = (byte) (i < regionSize ? lastRegion * regionSize + i : i - regionSize);
                if (segment.get(ValueLayout.JAVA_BYTE, i) != expected) {
                    throw new IllegalStateException("Mirror window reads " + segment.get(ValueLayout.JAVA_BYTE, i) +
                            " at " + i + " instead of " + expected);
                }
            }
            segment.set(ValueLayout.JAVA_BYTE, regionSize, (byte) 77);
            try (FileChannel channel = FileChannel.open(directory.resolve("second.map"))) {
                final ByteBuffer read = ByteBuffer.allocate(1);
                channel.read(read, 0);
                if (read.get(0) != 77) {
                    throw new IllegalStateException("Write through the mirror window not in the second file");
                }
            }
        } finally {
            Posix.munmap(address, 2L * regionSize);
        }
    }

    private long map(final long index) {
        return variant == Variant.SINGLE ? Posix.mmap(0, windowLength(), Posix.PROT_READ_WRITE, Posix.MAP_SHARED,
                first, index * regionSize) : mapMirror(index);
    }

    private long mapMirror(final long index) {
        final long span = Posix.reserve(2L * regionSize);
        Posix.mmap(span, regionSize, Posix.PROT_READ_WRITE, Posix.MAP_SHARED | Posix.MAP_FIXED, first,
                index * regionSize);
        final boolean last = index == REGIONS - 1;
        Posix.mmap(span + regionSize, regionSize, Posix.PROT_READ_WRITE, Posix.MAP_SHARED | Posix.MAP_FIXED,
                last ? second : first, last ? 0 : (index + 1) * regionSize);
        return span;
    }

    private long windowLength() {
        return variant == Variant.SINGLE ? regionSize + OVERLAP_SIZE : 2L * regionSize;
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
        if (faultsAtIteration != null && crossings > 0) {
            System.out.printf("%nfaults per crossing (variant=%s, regionSize=%d, touch=%s): minor %.1f, major %.2f%n",
                    variant, regionSize, touch, (double) faults[0] / crossings, (double) faults[1] / crossings);
        }
        Posix.munmap(window, windowLength());
        Posix.close(first);
        Posix.close(second);
        try (Stream<Path> paths = Files.walk(directory)) {
            for (final Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }

    @Benchmark
    public long crossRegion() {
        region = (region + 1) & (REGIONS - 1);
        final long previous = window;
        window = map(region);
        Posix.munmap(previous, windowLength());
        crossings++;
        return touch == Touch.NONE ? window : touchPages(touch == Touch.REGION ? regionSize : windowLength());
    }

    /** Reads a long per page of the window up to the length, faulting the pages in */
    private long touchPages(final long length) {
        final MemorySegment segment = MemorySegment.ofAddress(window).reinterpret(length);
        long sum = 0;
        for (long offset = 0; offset < length; offset += Posix.PAGE_SIZE) {
            sum += segment.get(ValueLayout.JAVA_LONG, offset);
        }
        return sum;
    }

    /** The POSIX calls of the spike, through FFM, on 64-bit Linux and macOS */
    private enum Posix {
        ;
        static final boolean MAC = System.getProperty("os.name").toLowerCase().startsWith("mac");
        static final int PROT_NONE = 0;
        static final int PROT_READ_WRITE = 1 | 2;
        static final int MAP_SHARED = 1;
        static final int MAP_PRIVATE = 2;
        static final int MAP_FIXED = 0x10;
        static final int MAP_ANONYMOUS = MAC ? 0x1000 : 0x20;
        static final int O_RDWR = 2;
        static final long MAP_FAILED = -1;
        static final int PAGE_SIZE = 4096;//the smallest; a page of 16 KB is read four times, faulted once

        private static final Linker LINKER = Linker.nativeLinker();
        private static final MethodHandle MMAP = handle("mmap", FunctionDescriptor.of(ValueLayout.JAVA_LONG,
                ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG));
        private static final MethodHandle MUNMAP = handle("munmap", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG));
        //open(path, flags, ...) is variadic: the mode is passed as its variadic argument, unused without O_CREAT
        private static final MethodHandle OPEN = LINKER.downcallHandle(find("open"), FunctionDescriptor.of(
                ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT),
                Linker.Option.firstVariadicArg(2));
        private static final MethodHandle CLOSE = handle("close", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT));

        private static MethodHandle handle(final String name, final FunctionDescriptor descriptor) {
            return LINKER.downcallHandle(find(name), descriptor);
        }

        private static MemorySegment find(final String name) {
            return LINKER.defaultLookup().find(name).orElseThrow(() -> new IllegalStateException("No " + name));
        }

        static long reserve(final long length) {
            return mmap(0, length, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        }

        static long mmap(final long address, final long length, final int prot, final int flags, final int fd,
                         final long offset) {
            final long result;
            try {
                result = (long) MMAP.invokeExact(address, length, prot, flags, fd, offset);
            } catch (final Throwable t) {
                throw new IllegalStateException("mmap failed", t);
            }
            if (result == MAP_FAILED) {
                throw new IllegalStateException("mmap failed: length " + length + ", offset " + offset);
            }
            return result;
        }

        static void munmap(final long address, final long length) {
            final int result;
            try {
                result = (int) MUNMAP.invokeExact(address, length);
            } catch (final Throwable t) {
                throw new IllegalStateException("munmap failed", t);
            }
            if (result != 0) {
                throw new IllegalStateException("munmap failed: address " + address + ", length " + length);
            }
        }

        static int open(final Path file) {
            final int fd;
            try (Arena arena = Arena.ofConfined()) {
                fd = (int) OPEN.invokeExact(arena.allocateFrom(file.toAbsolutePath().toString()), O_RDWR, 0);
            } catch (final Throwable t) {
                throw new IllegalStateException("open failed: " + file, t);
            }
            if (fd < 0) {
                throw new IllegalStateException("open failed: " + file);
            }
            return fd;
        }

        static void close(final int fd) {
            try {
                final int ignored = (int) CLOSE.invokeExact(fd);
            } catch (final Throwable t) {
                throw new IllegalStateException("close failed", t);
            }
        }
    }
}
