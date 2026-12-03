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
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import org.tools4j.mmap.core.buffer.Checksums;
import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;

import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;

/**
 * The latency of continuing a CRC-32C with the 8 bytes of a long, as the queue does with the entry index after the
 * checksum of the entry data: the JIT compiler's intrinsic over a buffer holding the long, as the queue computes it,
 * against a byte-wise table loop, the same loop unrolled by hand, slicing-by-4 (two rounds of 4 independent lookups
 * in 4 tables, 4 KB) and slicing-by-8 (8 independent lookups in 8 tables, 8 KB).
 * <p>
 * Each operation continues the result of the previous one, so that the operations form one dependency chain and the
 * time per operation is the latency, as for a single checksum per append, not the throughput of independent ones.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 2, jvmArgsAppend = "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED")
public class LongChecksumBenchmark {
    private static final int CHAIN_LENGTH = 1024;
    private static final int POLYNOMIAL = 0x82F63B78;
    /** {@code SLICES[k][i]}: the register after byte {@code i} followed by {@code k} zero bytes */
    private static final int[][] SLICES = slices();

    private final long[] values = new long[CHAIN_LENGTH];
    private final MutableMemoryBuffer scratch = MemoryBuffers.allocateDirect(Long.BYTES);
    private int crc;

    @Setup(Level.Trial)
    public void setup() {
        final SplittableRandom random = new SplittableRandom(42);
        for (int i = 0; i < CHAIN_LENGTH; i++) {
            //entry indices: positive, mostly small
            values[i] = random.nextLong(1L << (7 * (1 + (i & 7))));
        }
        for (final long value : values) {
            final int expected = intrinsic(scratch, crc, value);
            check(expected, loop(crc, value), "loop");
            check(expected, unrolled(crc, value), "unrolled");
            check(expected, slicingBy4(crc, value), "slicingBy4");
            check(expected, slicingBy8(crc, value), "slicingBy8");
            crc = expected;
        }
    }

    private static void check(final int expected, final int actual, final String name) {
        if (expected != actual) {
            throw new IllegalStateException(name + ": " + Integer.toHexString(actual) + " instead of " +
                    Integer.toHexString(expected));
        }
    }

    @Benchmark
    @OperationsPerInvocation(CHAIN_LENGTH)
    public int loop() {
        final long[] values = this.values;
        int crc = this.crc;
        for (final long value : values) {
            crc = loop(crc, value);
        }
        return this.crc = crc;
    }

    @Benchmark
    @OperationsPerInvocation(CHAIN_LENGTH)
    public int unrolled() {
        final long[] values = this.values;
        int crc = this.crc;
        for (final long value : values) {
            crc = unrolled(crc, value);
        }
        return this.crc = crc;
    }

    @Benchmark
    @OperationsPerInvocation(CHAIN_LENGTH)
    public int slicingBy4() {
        final long[] values = this.values;
        int crc = this.crc;
        for (final long value : values) {
            crc = slicingBy4(crc, value);
        }
        return this.crc = crc;
    }

    @Benchmark
    @OperationsPerInvocation(CHAIN_LENGTH)
    public int slicingBy8() {
        final long[] values = this.values;
        int crc = this.crc;
        for (final long value : values) {
            crc = slicingBy8(crc, value);
        }
        return this.crc = crc;
    }

    @Benchmark
    @OperationsPerInvocation(CHAIN_LENGTH)
    public int intrinsic() {
        final long[] values = this.values;
        final MutableMemoryBuffer scratch = this.scratch;
        int crc = this.crc;
        for (final long value : values) {
            crc = intrinsic(scratch, crc, value);
        }
        return this.crc = crc;
    }

    /** The table loop of {@link Checksums} for heap memory, over the 8 bytes of the long */
    private static int loop(final int crc, final long value) {
        final int[] table = SLICES[0];
        int r = ~crc;
        for (int shift = 0; shift < Long.SIZE; shift += Byte.SIZE) {
            r = table[(r ^ (int) (value >>> shift)) & 0xff] ^ (r >>> 8);
        }
        return ~r;
    }

    private static int unrolled(final int crc, final long value) {
        final int[] t = SLICES[0];
        int r = ~crc;
        r = t[(r ^ (int) value) & 0xff] ^ (r >>> 8);
        r = t[(r ^ (int) (value >>> 8)) & 0xff] ^ (r >>> 8);
        r = t[(r ^ (int) (value >>> 16)) & 0xff] ^ (r >>> 8);
        r = t[(r ^ (int) (value >>> 24)) & 0xff] ^ (r >>> 8);
        r = t[(r ^ (int) (value >>> 32)) & 0xff] ^ (r >>> 8);
        r = t[(r ^ (int) (value >>> 40)) & 0xff] ^ (r >>> 8);
        r = t[(r ^ (int) (value >>> 48)) & 0xff] ^ (r >>> 8);
        r = t[(r ^ (int) (value >>> 56)) & 0xff] ^ (r >>> 8);
        return ~r;
    }

    /**
     * Two rounds of 4 bytes, using the first 4 tables only: the register mixed into the 4 bytes, then each byte looked
     * up in the table of the bytes following it in the round
     */
    private static int slicingBy4(final int crc, final long value) {
        final int[][] s = SLICES;
        int r = ~crc ^ (int) value;
        r = s[3][r & 0xff] ^ s[2][(r >>> 8) & 0xff] ^ s[1][(r >>> 16) & 0xff] ^ s[0][r >>> 24];
        r ^= (int) (value >>> 32);
        r = s[3][r & 0xff] ^ s[2][(r >>> 8) & 0xff] ^ s[1][(r >>> 16) & 0xff] ^ s[0][r >>> 24];
        return ~r;
    }

    /** The register mixed into the low 4 bytes, then each byte looked up in the table of the bytes following it */
    private static int slicingBy8(final int crc, final long value) {
        final int[][] s = SLICES;
        final long v = value ^ (~crc & 0xffff_ffffL);
        return ~(s[7][(int) v & 0xff] ^ s[6][(int) (v >>> 8) & 0xff] ^
                s[5][(int) (v >>> 16) & 0xff] ^ s[4][(int) (v >>> 24) & 0xff] ^
                s[3][(int) (v >>> 32) & 0xff] ^ s[2][(int) (v >>> 40) & 0xff] ^
                s[1][(int) (v >>> 48) & 0xff] ^ s[0][(int) (v >>> 56)]);
    }

    private static int intrinsic(final MutableMemoryBuffer scratch, final int crc, final long value) {
        scratch.putLong(0, value);
        return Checksums.crc32c(crc, scratch, 0, Long.BYTES);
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
