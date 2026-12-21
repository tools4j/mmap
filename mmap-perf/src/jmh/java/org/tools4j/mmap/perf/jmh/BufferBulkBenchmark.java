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
import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;
import org.tools4j.mmap.perf.jmh.BufferAccessBenchmark.Backend;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/**
 * The time of each bulk operation of the memory buffers, copies, filling and text, one benchmark per implementation,
 * through Unsafe or FFM, over direct memory allocated by {@link MemoryBuffers#allocateDirect(int)} or heap memory; the
 * byte buffers on the other side of a copy are direct, the other memory buffer of the same kind as the measured one.
 * The counterpart of {@link BufferAccessBenchmark} for operations over a range.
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
public class BufferBulkBenchmark {
    @Param({"UNSAFE", "FFM"})
    public Backend backend;

    @Param({"DIRECT", "HEAP"})
    public BenchMemory memory;

    @Param({"64", "4096"})
    public int size;

    private MutableMemoryBuffer buffer;
    private MutableMemoryBuffer other;
    private byte[] bytes;
    private ByteBuffer byteBuffer;
    private String text;
    private final StringBuilder textBuilder = new StringBuilder();

    @Setup(Level.Trial)
    public void setup() {
        backend.select();
        buffer = allocate();
        other = allocate();
        backend.check();
        bytes = new byte[size];
        byteBuffer = ByteBuffer.allocateDirect(size);
        final char[] chars = new char[size];
        Arrays.fill(chars, 'x');
        text = new String(chars);
        buffer.putTextLatin1(0, text);
        other.putTextLatin1(0, text);
        textBuilder.ensureCapacity(size);
    }

    private MutableMemoryBuffer allocate() {
        return memory == BenchMemory.DIRECT ? MemoryBuffers.allocateDirect(size) : MemoryBuffers.allocateHeap(size);
    }

    @Benchmark
    public byte[] getBytesArray() {
        buffer.getBytes(0, bytes, 0, size);
        return bytes;
    }

    @Benchmark
    public ByteBuffer getBytesByteBuffer() {
        buffer.getBytes(0, byteBuffer, 0, size);
        return byteBuffer;
    }

    @Benchmark
    public void putBytesArray() {
        buffer.putBytes(0, bytes, 0, size);
    }

    @Benchmark
    public void putBytesBuffer() {
        buffer.putBytes(0, other, 0, size);
    }

    @Benchmark
    public void putBytesByteBuffer() {
        buffer.putBytes(0, byteBuffer, 0, size);
    }

    @Benchmark
    public void setMemory() {
        buffer.setMemory(0, size, (byte) 'x');
    }

    @Benchmark
    public int getTextLatin1() {
        textBuilder.setLength(0);
        return buffer.getTextLatin1(0, size, textBuilder);
    }

    @Benchmark
    public int putTextLatin1() {
        return buffer.putTextLatin1(0, text);
    }

    @Benchmark
    public int getTextUtf8() {
        textBuilder.setLength(0);
        return buffer.getTextUtf8(0, size, textBuilder);
    }

    @Benchmark
    public int putTextUtf8() {
        return buffer.putTextUtf8(0, text);
    }
}
