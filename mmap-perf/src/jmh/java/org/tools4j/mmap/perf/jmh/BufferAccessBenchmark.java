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
import org.tools4j.mmap.core.buffer.MemoryAccessMode;
import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;
import org.tools4j.mmap.core.buffer.impl.MemoryBufferImpl;
import org.tools4j.mmap.core.config.CoreConfigurations;

import java.util.concurrent.TimeUnit;

/**
 * The time of each single-value access of the memory buffers, one benchmark per accessor implementation, through
 * Unsafe or FFM, over direct memory allocated by {@link MemoryBuffers#allocateDirect(int)} or heap memory, plus the
 * growth of an expandable buffer: to compare the buffers before and after a change, e.g. reachability fences, rather
 * than with other implementations, which {@link BufferLoopBenchmark} and {@link BufferSingleOpBenchmark} do.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 2, jvmArgsAppend = {
        "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
        "--enable-native-access=ALL-UNNAMED"
})
@SuppressWarnings("FieldMayBeFinal")//the values written, see below
public class BufferAccessBenchmark {
    private static final int INDEX = 8;
    private static final int CAPACITY = 64;
    private static final int GROWN_CAPACITY = 4096;

    /** How the memory buffers access memory, chosen once per JVM, which JMH forks per parameter combination */
    public enum Backend {
        UNSAFE,
        FFM;

        void select() {
            if (this == FFM) {
                System.setProperty(CoreConfigurations.MEMORY_ACCESS_PROPERTY, MemoryAccessMode.FFM.name());
            }
        }

        /** Checks that the buffers access memory as selected, i.e. that no buffer was created before selecting it */
        void check() {
            if (!MemoryBufferImpl.memoryAccessMode().name().equals(name())) {
                throw new IllegalStateException("Memory access mode " + MemoryBufferImpl.memoryAccessMode() +
                        " instead of " + this);
            }
        }
    }

    @Param({"UNSAFE", "FFM"})
    public Backend backend;

    @Param({"DIRECT", "HEAP"})
    public BenchMemory memory;

    private MutableMemoryBuffer buffer;
    //not final, so that the JIT compiler does not fold the values written into the accesses
    private byte byteValue = 7;
    private short shortValue = 7;
    private char charValue = 7;
    private int intValue = 7;
    private long longValue = 7;

    @Setup(Level.Trial)
    public void setup() {
        backend.select();
        buffer = memory == BenchMemory.DIRECT ? MemoryBuffers.allocateDirect(CAPACITY) :
                MemoryBuffers.allocateHeap(CAPACITY);
        backend.check();
    }

    //--- plain reads ---

    @Benchmark
    public byte getByte() {
        return buffer.getByte(INDEX);
    }

    @Benchmark
    public short getShort() {
        return buffer.getShort(INDEX);
    }

    @Benchmark
    public char getChar() {
        return buffer.getChar(INDEX);
    }

    @Benchmark
    public int getInt() {
        return buffer.getInt(INDEX);
    }

    @Benchmark
    public long getLong() {
        return buffer.getLong(INDEX);
    }

    //--- plain writes ---

    @Benchmark
    public void putByte() {
        buffer.putByte(INDEX, byteValue);
    }

    @Benchmark
    public void putShort() {
        buffer.putShort(INDEX, shortValue);
    }

    @Benchmark
    public void putChar() {
        buffer.putChar(INDEX, charValue);
    }

    @Benchmark
    public void putInt() {
        buffer.putInt(INDEX, intValue);
    }

    @Benchmark
    public void putLong() {
        buffer.putLong(INDEX, longValue);
    }

    //--- volatile access to small types ---

    @Benchmark
    public byte getByteVolatile() {
        return buffer.getByteVolatile(INDEX);
    }

    @Benchmark
    public void putByteVolatile() {
        buffer.putByteVolatile(INDEX, byteValue);
    }

    @Benchmark
    public short getShortVolatile() {
        return buffer.getShortVolatile(INDEX);
    }

    @Benchmark
    public void putShortVolatile() {
        buffer.putShortVolatile(INDEX, shortValue);
    }

    @Benchmark
    public char getCharVolatile() {
        return buffer.getCharVolatile(INDEX);
    }

    @Benchmark
    public void putCharVolatile() {
        buffer.putCharVolatile(INDEX, charValue);
    }

    //--- ordered and atomic int access ---

    @Benchmark
    public int getIntOpaque() {
        return buffer.getIntOpaque(INDEX);
    }

    @Benchmark
    public int getIntAcquire() {
        return buffer.getIntAcquire(INDEX);
    }

    @Benchmark
    public int getIntVolatile() {
        return buffer.getIntVolatile(INDEX);
    }

    @Benchmark
    public void putIntOpaque() {
        buffer.putIntOpaque(INDEX, intValue);
    }

    @Benchmark
    public void putIntRelease() {
        buffer.putIntRelease(INDEX, intValue);
    }

    @Benchmark
    public void putIntVolatile() {
        buffer.putIntVolatile(INDEX, intValue);
    }

    @Benchmark
    public boolean compareAndSetInt() {
        final int value = intValue;
        return buffer.compareAndSetInt(INDEX, value, value);
    }

    @Benchmark
    public int compareAndExchangeInt() {
        final int value = intValue;
        return buffer.compareAndExchangeInt(INDEX, value, value);
    }

    @Benchmark
    public int getAndAddInt() {
        return buffer.getAndAddInt(INDEX, intValue);
    }

    @Benchmark
    public int getAndSetInt() {
        return buffer.getAndSetInt(INDEX, intValue);
    }

    //--- ordered and atomic long access ---

    @Benchmark
    public long getLongOpaque() {
        return buffer.getLongOpaque(INDEX);
    }

    @Benchmark
    public long getLongAcquire() {
        return buffer.getLongAcquire(INDEX);
    }

    @Benchmark
    public long getLongVolatile() {
        return buffer.getLongVolatile(INDEX);
    }

    @Benchmark
    public void putLongOpaque() {
        buffer.putLongOpaque(INDEX, longValue);
    }

    @Benchmark
    public void putLongRelease() {
        buffer.putLongRelease(INDEX, longValue);
    }

    @Benchmark
    public void putLongVolatile() {
        buffer.putLongVolatile(INDEX, longValue);
    }

    @Benchmark
    public boolean compareAndSetLong() {
        final long value = longValue;
        return buffer.compareAndSetLong(INDEX, value, value);
    }

    @Benchmark
    public long compareAndExchangeLong() {
        final long value = longValue;
        return buffer.compareAndExchangeLong(INDEX, value, value);
    }

    @Benchmark
    public long getAndAddLong() {
        return buffer.getAndAddLong(INDEX, longValue);
    }

    @Benchmark
    public long getAndSetLong() {
        return buffer.getAndSetLong(INDEX, longValue);
    }

    //--- growth ---

    /** Grows a new expandable buffer once, allocating the buffer and its memory twice, dominated by allocation */
    @Benchmark
    public MutableMemoryBuffer grow() {
        final MutableMemoryBuffer expandable = memory == BenchMemory.DIRECT ? MemoryBuffers.expandableDirect(CAPACITY) :
                MemoryBuffers.expandableHeap(CAPACITY);
        expandable.ensureCapacity(GROWN_CAPACITY);
        return expandable;
    }
}
