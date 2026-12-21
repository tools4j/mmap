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
import org.openjdk.jmh.annotations.Warmup;
import org.tools4j.mmap.core.buffer.Checksums;
import org.tools4j.mmap.core.buffer.MemoryBuffer;
import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;

import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;

/**
 * The time of a CRC-32C over a range of a buffer, for the software checksum of {@link Checksums}, used for heap
 * memory and for direct memory without access to the JDK's internals: {@link Checksums#crc32c(MemoryBuffer, int, int)}
 * over heap memory (slicing by 4) against a byte-wise table loop and slicing by 8, with the JIT compiler's intrinsic
 * over direct memory for reference.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 2, jvmArgsAppend = "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED")
public class RangeChecksumBenchmark {
    private static final int POLYNOMIAL = 0x82F63B78;
    /** {@code SLICES[k][i]}: the register after byte {@code i} followed by {@code k} zero bytes */
    private static final int[][] SLICES = slices();

    @Param({"64", "1024", "65536"})
    public int length;

    private MutableMemoryBuffer heap;
    private MutableMemoryBuffer direct;

    @Setup(Level.Trial)
    public void setup() {
        final byte[] bytes = new byte[length];
        new SplittableRandom(42).nextBytes(bytes);
        heap = MemoryBuffers.allocateHeap(length);
        direct = MemoryBuffers.allocateDirect(length);
        heap.putBytes(0, bytes);
        direct.putBytes(0, bytes);
        final int expected = Checksums.crc32c(direct, 0, length);
        check(expected, Checksums.crc32c(heap, 0, length), "slicingBy4");
        check(expected, loop(heap, length), "loop");
        check(expected, slicingBy8(heap, length), "slicingBy8");
    }

    private static void check(final int expected, final int actual, final String name) {
        if (expected != actual) {
            throw new IllegalStateException(name + ": " + Integer.toHexString(actual) + " instead of " +
                    Integer.toHexString(expected));
        }
    }

    @Benchmark
    public int intrinsic() {
        return Checksums.crc32c(direct, 0, length);
    }

    @Benchmark
    public int slicingBy4() {
        return Checksums.crc32c(heap, 0, length);
    }

    @Benchmark
    public int loop() {
        return loop(heap, length);
    }

    @Benchmark
    public int slicingBy8() {
        return slicingBy8(heap, length);
    }

    /** The former software checksum of {@link Checksums}, one table lookup per byte */
    private static int loop(final MemoryBuffer buffer, final int length) {
        final int[] table = SLICES[0];
        int r = ~0;
        for (int i = 0; i < length; i++) {
            r = table[(r ^ buffer.getByte(i)) & 0xff] ^ (r >>> 8);
        }
        return ~r;
    }

    /** 8 bytes at a time read as a little-endian long, the register mixed into the low 4, the rest byte-wise */
    private static int slicingBy8(final MemoryBuffer buffer, final int length) {
        final int[][] s = SLICES;
        int r = ~0;
        int i = 0;
        for (final int lastLong = length - Long.BYTES; i <= lastLong; i += Long.BYTES) {
            final long v = buffer.getLong(i) ^ (r & 0xffff_ffffL);
            r = s[7][(int) v & 0xff] ^ s[6][(int) (v >>> 8) & 0xff] ^
                    s[5][(int) (v >>> 16) & 0xff] ^ s[4][(int) (v >>> 24) & 0xff] ^
                    s[3][(int) (v >>> 32) & 0xff] ^ s[2][(int) (v >>> 40) & 0xff] ^
                    s[1][(int) (v >>> 48) & 0xff] ^ s[0][(int) (v >>> 56)];
        }
        for (; i < length; i++) {
            r = s[0][(r ^ buffer.getByte(i)) & 0xff] ^ (r >>> 8);
        }
        return ~r;
    }

    private static int[][] slices() {
        final int[][] slices = new int[8][256];
        for (int i = 0; i < 256; i++) {
            int r = i;
            for (int bit = 0; bit < 8; bit++) {
                r = (r & 1) != 0 ? (r >>> 1) ^ POLYNOMIAL : r >>> 1;
            }
            slices[0][i] = r;
        }
        for (int k = 1; k < 8; k++) {
            for (int i = 0; i < 256; i++) {
                final int previous = slices[k - 1][i];
                slices[k][i] = (previous >>> 8) ^ slices[0][previous & 0xff];
            }
        }
        return slices;
    }
}
