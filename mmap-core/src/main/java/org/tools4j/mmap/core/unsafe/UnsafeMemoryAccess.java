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
package org.tools4j.mmap.core.unsafe;

import java.nio.Buffer;
import java.nio.ByteBuffer;

import static org.tools4j.mmap.core.unsafe.UnsafeAccess.UNSAFE;

/**
 * Memory access through {@code jdk.internal.misc.Unsafe}, the default.
 * <p>
 * Direct memory is accessed with a null base. A heap base is a {@code byte[]} or a {@code long[]}, and each plain
 * access passes it to Unsafe with its array type: a {@code byte[]} by the {@code byte[]} overloads, a {@code long[]}
 * cast by the others, where only it arrives. The JIT compiler treats a plain access through a base of unknown type as
 * one that may touch any field of any object, so in a loop it reloads the buffer's own fields on every access and
 * doesn't unroll or vectorise it, which made loops over heap memory, and over direct memory at call sites that also
 * see heap memory, three to six times slower; the type check of the cast is moved out of the loop. Ordered and atomic
 * accesses pass the base as it is: their barriers make each access load the buffer's fields again anyway, and keep
 * the type check in the loop, a load of the array's class per access, which made loops of them over heap memory up
 * to a fifth slower.
 */
@SuppressWarnings("RedundantCast")
@Unsafe
public enum UnsafeMemoryAccess implements MemoryAccess {
    /** The only instance. */
    INSTANCE;

    private static final long BYTE_ARRAY_BASE_OFFSET = arrayBaseOffset(byte[].class);
    private static final long LONG_ARRAY_BASE_OFFSET = arrayBaseOffset(long[].class);
    private static final long BUFFER_ADDRESS_OFFSET = UNSAFE.objectFieldOffset(Buffer.class, "address");
    private static final long BYTE_BUFFER_ARRAY_OFFSET = UNSAFE.objectFieldOffset(ByteBuffer.class, "hb");
    private static final long BYTE_BUFFER_ARRAY_OFFSET_OFFSET = UNSAFE.objectFieldOffset(ByteBuffer.class, "offset");

    /**
     * Calls {@code Unsafe.arrayBaseOffset} reflectively: it returns an int up to Java 22 and a long since Java 23, and
     * a direct call compiles to the descriptor of the JDK compiling it, failing on the other versions.
     */
    private static long arrayBaseOffset(final Class<?> arrayClass) {
        try {
            return ((Number) jdk.internal.misc.Unsafe.class.getMethod("arrayBaseOffset", Class.class)
                    .invoke(UNSAFE, arrayClass)).longValue();
        } catch (final ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot get the base offset of " + arrayClass.getSimpleName(), e);
        }
    }

    @Override
    public Object heapBase(final byte[] array) {
        return array;
    }

    @Override
    public Object heapBase(final long[] array) {
        return array;
    }

    @Override
    public long heapOffset(final byte[] array, final int byteOffset) {
        return BYTE_ARRAY_BASE_OFFSET + byteOffset;
    }

    @Override
    public long heapOffset(final long[] array, final int byteOffset) {
        return LONG_ARRAY_BASE_OFFSET + byteOffset;
    }

    /** Reads the array of a heap byte buffer from its field, since read-only ones hide it. */
    @Override
    public Object heapBase(final ByteBuffer buffer) {
        final Object array = UNSAFE.getReference(buffer, BYTE_BUFFER_ARRAY_OFFSET);
        if (array == null) {
            throw new IllegalArgumentException("Cannot wrap a heap byte buffer not backed by a byte[]: " + buffer);
        }
        return array;
    }

    @Override
    public long heapOffset(final ByteBuffer buffer, final int byteOffset) {
        return BYTE_ARRAY_BASE_OFFSET + UNSAFE.getInt(buffer, BYTE_BUFFER_ARRAY_OFFSET_OFFSET) + byteOffset;
    }

    @Override
    public long address(final ByteBuffer buffer) {
        return UNSAFE.getLong(buffer, BUFFER_ADDRESS_OFFSET);
    }

    @Override
    public byte getByte(final long address) {
        return UNSAFE.getByte(null, address);
    }

    @Override
    public byte getByte(final Object base, final long offset) {
        return UNSAFE.getByte((long[]) base, offset);
    }

    @Override
    public byte getByte(final byte[] base, final long offset) {
        return UNSAFE.getByte(base, offset);
    }

    @Override
    public void putByte(final long address, final byte value) {
        UNSAFE.putByte(null, address, value);
    }

    @Override
    public void putByte(final Object base, final long offset, final byte value) {
        UNSAFE.putByte((long[]) base, offset, value);
    }

    @Override
    public void putByte(final byte[] base, final long offset, final byte value) {
        UNSAFE.putByte(base, offset, value);
    }

    @Override
    public short getShort(final long address) {
        return UNSAFE.getShortUnaligned(null, address);
    }

    @Override
    public short getShort(final Object base, final long offset) {
        return UNSAFE.getShortUnaligned((long[]) base, offset);
    }

    @Override
    public short getShort(final byte[] base, final long offset) {
        return UNSAFE.getShortUnaligned(base, offset);
    }

    @Override
    public void putShort(final long address, final short value) {
        UNSAFE.putShortUnaligned(null, address, value);
    }

    @Override
    public void putShort(final Object base, final long offset, final short value) {
        UNSAFE.putShortUnaligned((long[]) base, offset, value);
    }

    @Override
    public void putShort(final byte[] base, final long offset, final short value) {
        UNSAFE.putShortUnaligned(base, offset, value);
    }

    @Override
    public char getChar(final long address) {
        return UNSAFE.getCharUnaligned(null, address);
    }

    @Override
    public char getChar(final Object base, final long offset) {
        return UNSAFE.getCharUnaligned((long[]) base, offset);
    }

    @Override
    public char getChar(final byte[] base, final long offset) {
        return UNSAFE.getCharUnaligned(base, offset);
    }

    @Override
    public void putChar(final long address, final char value) {
        UNSAFE.putCharUnaligned(null, address, value);
    }

    @Override
    public void putChar(final Object base, final long offset, final char value) {
        UNSAFE.putCharUnaligned((long[]) base, offset, value);
    }

    @Override
    public void putChar(final byte[] base, final long offset, final char value) {
        UNSAFE.putCharUnaligned(base, offset, value);
    }

    @Override
    public int getInt(final long address) {
        return UNSAFE.getIntUnaligned(null, address);
    }

    @Override
    public int getInt(final Object base, final long offset) {
        return UNSAFE.getIntUnaligned((long[]) base, offset);
    }

    @Override
    public int getInt(final byte[] base, final long offset) {
        return UNSAFE.getIntUnaligned(base, offset);
    }

    @Override
    public void putInt(final long address, final int value) {
        UNSAFE.putIntUnaligned(null, address, value);
    }

    @Override
    public void putInt(final Object base, final long offset, final int value) {
        UNSAFE.putIntUnaligned((long[]) base, offset, value);
    }

    @Override
    public void putInt(final byte[] base, final long offset, final int value) {
        UNSAFE.putIntUnaligned(base, offset, value);
    }

    @Override
    public long getLong(final long address) {
        return UNSAFE.getLongUnaligned(null, address);
    }

    @Override
    public long getLong(final Object base, final long offset) {
        return UNSAFE.getLongUnaligned((long[]) base, offset);
    }

    @Override
    public long getLong(final byte[] base, final long offset) {
        return UNSAFE.getLongUnaligned(base, offset);
    }

    @Override
    public void putLong(final long address, final long value) {
        UNSAFE.putLongUnaligned(null, address, value);
    }

    @Override
    public void putLong(final Object base, final long offset, final long value) {
        UNSAFE.putLongUnaligned((long[]) base, offset, value);
    }

    @Override
    public void putLong(final byte[] base, final long offset, final long value) {
        UNSAFE.putLongUnaligned(base, offset, value);
    }

    @Override
    public byte getByteOpaque(final long address) {
        return UNSAFE.getByteOpaque(null, address);
    }

    @Override
    public byte getByteOpaque(final Object base, final long offset) {
        return UNSAFE.getByteOpaque(base, offset);
    }

    @Override
    public byte getByteOpaque(final byte[] base, final long offset) {
        return UNSAFE.getByteOpaque(base, offset);
    }

    @Override
    public byte getByteAcquire(final long address) {
        return UNSAFE.getByteAcquire(null, address);
    }

    @Override
    public byte getByteAcquire(final Object base, final long offset) {
        return UNSAFE.getByteAcquire(base, offset);
    }

    @Override
    public byte getByteAcquire(final byte[] base, final long offset) {
        return UNSAFE.getByteAcquire(base, offset);
    }

    @Override
    public byte getByteVolatile(final long address) {
        return UNSAFE.getByteVolatile(null, address);
    }

    @Override
    public byte getByteVolatile(final Object base, final long offset) {
        return UNSAFE.getByteVolatile(base, offset);
    }

    @Override
    public byte getByteVolatile(final byte[] base, final long offset) {
        return UNSAFE.getByteVolatile(base, offset);
    }

    @Override
    public void putByteOpaque(final long address, final byte value) {
        UNSAFE.putByteOpaque(null, address, value);
    }

    @Override
    public void putByteOpaque(final Object base, final long offset, final byte value) {
        UNSAFE.putByteOpaque(base, offset, value);
    }

    @Override
    public void putByteOpaque(final byte[] base, final long offset, final byte value) {
        UNSAFE.putByteOpaque(base, offset, value);
    }

    @Override
    public void putByteRelease(final long address, final byte value) {
        UNSAFE.putByteRelease(null, address, value);
    }

    @Override
    public void putByteRelease(final Object base, final long offset, final byte value) {
        UNSAFE.putByteRelease(base, offset, value);
    }

    @Override
    public void putByteRelease(final byte[] base, final long offset, final byte value) {
        UNSAFE.putByteRelease(base, offset, value);
    }

    @Override
    public void putByteVolatile(final long address, final byte value) {
        UNSAFE.putByteVolatile(null, address, value);
    }

    @Override
    public void putByteVolatile(final Object base, final long offset, final byte value) {
        UNSAFE.putByteVolatile(base, offset, value);
    }

    @Override
    public void putByteVolatile(final byte[] base, final long offset, final byte value) {
        UNSAFE.putByteVolatile(base, offset, value);
    }

    @Override
    public short getShortOpaque(final long address) {
        return UNSAFE.getShortOpaque(null, address);
    }

    @Override
    public short getShortOpaque(final Object base, final long offset) {
        return UNSAFE.getShortOpaque(base, offset);
    }

    @Override
    public short getShortAcquire(final long address) {
        return UNSAFE.getShortAcquire(null, address);
    }

    @Override
    public short getShortAcquire(final Object base, final long offset) {
        return UNSAFE.getShortAcquire(base, offset);
    }

    @Override
    public short getShortVolatile(final long address) {
        return UNSAFE.getShortVolatile(null, address);
    }

    @Override
    public short getShortVolatile(final Object base, final long offset) {
        return UNSAFE.getShortVolatile(base, offset);
    }

    @Override
    public void putShortOpaque(final long address, final short value) {
        UNSAFE.putShortOpaque(null, address, value);
    }

    @Override
    public void putShortOpaque(final Object base, final long offset, final short value) {
        UNSAFE.putShortOpaque(base, offset, value);
    }

    @Override
    public void putShortRelease(final long address, final short value) {
        UNSAFE.putShortRelease(null, address, value);
    }

    @Override
    public void putShortRelease(final Object base, final long offset, final short value) {
        UNSAFE.putShortRelease(base, offset, value);
    }

    @Override
    public void putShortVolatile(final long address, final short value) {
        UNSAFE.putShortVolatile(null, address, value);
    }

    @Override
    public void putShortVolatile(final Object base, final long offset, final short value) {
        UNSAFE.putShortVolatile(base, offset, value);
    }

    @Override
    public char getCharOpaque(final long address) {
        return UNSAFE.getCharOpaque(null, address);
    }

    @Override
    public char getCharOpaque(final Object base, final long offset) {
        return UNSAFE.getCharOpaque(base, offset);
    }

    @Override
    public char getCharAcquire(final long address) {
        return UNSAFE.getCharAcquire(null, address);
    }

    @Override
    public char getCharAcquire(final Object base, final long offset) {
        return UNSAFE.getCharAcquire(base, offset);
    }

    @Override
    public char getCharVolatile(final long address) {
        return UNSAFE.getCharVolatile(null, address);
    }

    @Override
    public char getCharVolatile(final Object base, final long offset) {
        return UNSAFE.getCharVolatile(base, offset);
    }

    @Override
    public void putCharOpaque(final long address, final char value) {
        UNSAFE.putCharOpaque(null, address, value);
    }

    @Override
    public void putCharOpaque(final Object base, final long offset, final char value) {
        UNSAFE.putCharOpaque(base, offset, value);
    }

    @Override
    public void putCharRelease(final long address, final char value) {
        UNSAFE.putCharRelease(null, address, value);
    }

    @Override
    public void putCharRelease(final Object base, final long offset, final char value) {
        UNSAFE.putCharRelease(base, offset, value);
    }

    @Override
    public void putCharVolatile(final long address, final char value) {
        UNSAFE.putCharVolatile(null, address, value);
    }

    @Override
    public void putCharVolatile(final Object base, final long offset, final char value) {
        UNSAFE.putCharVolatile(base, offset, value);
    }

    @Override
    public int getIntOpaque(final long address) {
        return UNSAFE.getIntOpaque(null, address);
    }

    @Override
    public int getIntOpaque(final Object base, final long offset) {
        return UNSAFE.getIntOpaque(base, offset);
    }

    @Override
    public int getIntAcquire(final long address) {
        return UNSAFE.getIntAcquire(null, address);
    }

    @Override
    public int getIntAcquire(final Object base, final long offset) {
        return UNSAFE.getIntAcquire(base, offset);
    }

    @Override
    public int getIntVolatile(final long address) {
        return UNSAFE.getIntVolatile(null, address);
    }

    @Override
    public int getIntVolatile(final Object base, final long offset) {
        return UNSAFE.getIntVolatile(base, offset);
    }

    @Override
    public void putIntOpaque(final long address, final int value) {
        UNSAFE.putIntOpaque(null, address, value);
    }

    @Override
    public void putIntOpaque(final Object base, final long offset, final int value) {
        UNSAFE.putIntOpaque(base, offset, value);
    }

    @Override
    public void putIntRelease(final long address, final int value) {
        UNSAFE.putIntRelease(null, address, value);
    }

    @Override
    public void putIntRelease(final Object base, final long offset, final int value) {
        UNSAFE.putIntRelease(base, offset, value);
    }

    @Override
    public void putIntVolatile(final long address, final int value) {
        UNSAFE.putIntVolatile(null, address, value);
    }

    @Override
    public void putIntVolatile(final Object base, final long offset, final int value) {
        UNSAFE.putIntVolatile(base, offset, value);
    }

    @Override
    public boolean compareAndSetInt(final long address, final int expected, final int update) {
        return UNSAFE.compareAndSetInt(null, address, expected, update);
    }

    @Override
    public boolean compareAndSetInt(final Object base, final long offset, final int expected, final int update) {
        return UNSAFE.compareAndSetInt(base, offset, expected, update);
    }

    @Override
    public int compareAndExchangeInt(final long address, final int expected, final int update) {
        return UNSAFE.compareAndExchangeInt(null, address, expected, update);
    }

    @Override
    public int compareAndExchangeInt(final Object base, final long offset, final int expected, final int update) {
        return UNSAFE.compareAndExchangeInt(base, offset, expected, update);
    }

    @Override
    public int compareAndExchangeIntAcquire(final long address, final int expected, final int update) {
        return UNSAFE.compareAndExchangeIntAcquire(null, address, expected, update);
    }

    @Override
    public int compareAndExchangeIntAcquire(final Object base, final long offset,
                                            final int expected, final int update) {
        return UNSAFE.compareAndExchangeIntAcquire(base, offset, expected, update);
    }

    @Override
    public int compareAndExchangeIntRelease(final long address, final int expected, final int update) {
        return UNSAFE.compareAndExchangeIntRelease(null, address, expected, update);
    }

    @Override
    public int compareAndExchangeIntRelease(final Object base, final long offset,
                                            final int expected, final int update) {
        return UNSAFE.compareAndExchangeIntRelease(base, offset, expected, update);
    }

    @Override
    public int getAndAddInt(final long address, final int delta) {
        return UNSAFE.getAndAddInt(null, address, delta);
    }

    @Override
    public int getAndAddInt(final Object base, final long offset, final int delta) {
        return UNSAFE.getAndAddInt(base, offset, delta);
    }

    @Override
    public int getAndSetInt(final long address, final int value) {
        return UNSAFE.getAndSetInt(null, address, value);
    }

    @Override
    public int getAndSetInt(final Object base, final long offset, final int value) {
        return UNSAFE.getAndSetInt(base, offset, value);
    }

    @Override
    public int getAndBitwiseOrInt(final long address, final int mask) {
        return UNSAFE.getAndBitwiseOrInt(null, address, mask);
    }

    @Override
    public int getAndBitwiseOrInt(final Object base, final long offset, final int mask) {
        return UNSAFE.getAndBitwiseOrInt(base, offset, mask);
    }

    @Override
    public int getAndBitwiseOrIntAcquire(final long address, final int mask) {
        return UNSAFE.getAndBitwiseOrIntAcquire(null, address, mask);
    }

    @Override
    public int getAndBitwiseOrIntAcquire(final Object base, final long offset, final int mask) {
        return UNSAFE.getAndBitwiseOrIntAcquire(base, offset, mask);
    }

    @Override
    public int getAndBitwiseOrIntRelease(final long address, final int mask) {
        return UNSAFE.getAndBitwiseOrIntRelease(null, address, mask);
    }

    @Override
    public int getAndBitwiseOrIntRelease(final Object base, final long offset, final int mask) {
        return UNSAFE.getAndBitwiseOrIntRelease(base, offset, mask);
    }

    @Override
    public int getAndBitwiseAndInt(final long address, final int mask) {
        return UNSAFE.getAndBitwiseAndInt(null, address, mask);
    }

    @Override
    public int getAndBitwiseAndInt(final Object base, final long offset, final int mask) {
        return UNSAFE.getAndBitwiseAndInt(base, offset, mask);
    }

    @Override
    public int getAndBitwiseAndIntAcquire(final long address, final int mask) {
        return UNSAFE.getAndBitwiseAndIntAcquire(null, address, mask);
    }

    @Override
    public int getAndBitwiseAndIntAcquire(final Object base, final long offset, final int mask) {
        return UNSAFE.getAndBitwiseAndIntAcquire(base, offset, mask);
    }

    @Override
    public int getAndBitwiseAndIntRelease(final long address, final int mask) {
        return UNSAFE.getAndBitwiseAndIntRelease(null, address, mask);
    }

    @Override
    public int getAndBitwiseAndIntRelease(final Object base, final long offset, final int mask) {
        return UNSAFE.getAndBitwiseAndIntRelease(base, offset, mask);
    }

    @Override
    public int getAndBitwiseXorInt(final long address, final int mask) {
        return UNSAFE.getAndBitwiseXorInt(null, address, mask);
    }

    @Override
    public int getAndBitwiseXorInt(final Object base, final long offset, final int mask) {
        return UNSAFE.getAndBitwiseXorInt(base, offset, mask);
    }

    @Override
    public int getAndBitwiseXorIntAcquire(final long address, final int mask) {
        return UNSAFE.getAndBitwiseXorIntAcquire(null, address, mask);
    }

    @Override
    public int getAndBitwiseXorIntAcquire(final Object base, final long offset, final int mask) {
        return UNSAFE.getAndBitwiseXorIntAcquire(base, offset, mask);
    }

    @Override
    public int getAndBitwiseXorIntRelease(final long address, final int mask) {
        return UNSAFE.getAndBitwiseXorIntRelease(null, address, mask);
    }

    @Override
    public int getAndBitwiseXorIntRelease(final Object base, final long offset, final int mask) {
        return UNSAFE.getAndBitwiseXorIntRelease(base, offset, mask);
    }

    @Override
    public long getLongOpaque(final long address) {
        return UNSAFE.getLongOpaque(null, address);
    }

    @Override
    public long getLongOpaque(final Object base, final long offset) {
        return UNSAFE.getLongOpaque(base, offset);
    }

    @Override
    public long getLongAcquire(final long address) {
        return UNSAFE.getLongAcquire(null, address);
    }

    @Override
    public long getLongAcquire(final Object base, final long offset) {
        return UNSAFE.getLongAcquire(base, offset);
    }

    @Override
    public long getLongVolatile(final long address) {
        return UNSAFE.getLongVolatile(null, address);
    }

    @Override
    public long getLongVolatile(final Object base, final long offset) {
        return UNSAFE.getLongVolatile(base, offset);
    }

    @Override
    public void putLongOpaque(final long address, final long value) {
        UNSAFE.putLongOpaque(null, address, value);
    }

    @Override
    public void putLongOpaque(final Object base, final long offset, final long value) {
        UNSAFE.putLongOpaque(base, offset, value);
    }

    @Override
    public void putLongRelease(final long address, final long value) {
        UNSAFE.putLongRelease(null, address, value);
    }

    @Override
    public void putLongRelease(final Object base, final long offset, final long value) {
        UNSAFE.putLongRelease(base, offset, value);
    }

    @Override
    public void putLongVolatile(final long address, final long value) {
        UNSAFE.putLongVolatile(null, address, value);
    }

    @Override
    public void putLongVolatile(final Object base, final long offset, final long value) {
        UNSAFE.putLongVolatile(base, offset, value);
    }

    @Override
    public boolean compareAndSetLong(final long address, final long expected, final long update) {
        return UNSAFE.compareAndSetLong(null, address, expected, update);
    }

    @Override
    public boolean compareAndSetLong(final Object base, final long offset, final long expected, final long update) {
        return UNSAFE.compareAndSetLong(base, offset, expected, update);
    }

    @Override
    public long compareAndExchangeLong(final long address, final long expected, final long update) {
        return UNSAFE.compareAndExchangeLong(null, address, expected, update);
    }

    @Override
    public long compareAndExchangeLong(final Object base, final long offset, final long expected, final long update) {
        return UNSAFE.compareAndExchangeLong(base, offset, expected, update);
    }

    @Override
    public long compareAndExchangeLongAcquire(final long address, final long expected, final long update) {
        return UNSAFE.compareAndExchangeLongAcquire(null, address, expected, update);
    }

    @Override
    public long compareAndExchangeLongAcquire(final Object base, final long offset,
                                              final long expected, final long update) {
        return UNSAFE.compareAndExchangeLongAcquire(base, offset, expected, update);
    }

    @Override
    public long compareAndExchangeLongRelease(final long address, final long expected, final long update) {
        return UNSAFE.compareAndExchangeLongRelease(null, address, expected, update);
    }

    @Override
    public long compareAndExchangeLongRelease(final Object base, final long offset,
                                              final long expected, final long update) {
        return UNSAFE.compareAndExchangeLongRelease(base, offset, expected, update);
    }

    @Override
    public long getAndAddLong(final long address, final long delta) {
        return UNSAFE.getAndAddLong(null, address, delta);
    }

    @Override
    public long getAndAddLong(final Object base, final long offset, final long delta) {
        return UNSAFE.getAndAddLong(base, offset, delta);
    }

    @Override
    public long getAndSetLong(final long address, final long value) {
        return UNSAFE.getAndSetLong(null, address, value);
    }

    @Override
    public long getAndSetLong(final Object base, final long offset, final long value) {
        return UNSAFE.getAndSetLong(base, offset, value);
    }

    @Override
    public long getAndBitwiseOrLong(final long address, final long mask) {
        return UNSAFE.getAndBitwiseOrLong(null, address, mask);
    }

    @Override
    public long getAndBitwiseOrLong(final Object base, final long offset, final long mask) {
        return UNSAFE.getAndBitwiseOrLong(base, offset, mask);
    }

    @Override
    public long getAndBitwiseOrLongAcquire(final long address, final long mask) {
        return UNSAFE.getAndBitwiseOrLongAcquire(null, address, mask);
    }

    @Override
    public long getAndBitwiseOrLongAcquire(final Object base, final long offset, final long mask) {
        return UNSAFE.getAndBitwiseOrLongAcquire(base, offset, mask);
    }

    @Override
    public long getAndBitwiseOrLongRelease(final long address, final long mask) {
        return UNSAFE.getAndBitwiseOrLongRelease(null, address, mask);
    }

    @Override
    public long getAndBitwiseOrLongRelease(final Object base, final long offset, final long mask) {
        return UNSAFE.getAndBitwiseOrLongRelease(base, offset, mask);
    }

    @Override
    public long getAndBitwiseAndLong(final long address, final long mask) {
        return UNSAFE.getAndBitwiseAndLong(null, address, mask);
    }

    @Override
    public long getAndBitwiseAndLong(final Object base, final long offset, final long mask) {
        return UNSAFE.getAndBitwiseAndLong(base, offset, mask);
    }

    @Override
    public long getAndBitwiseAndLongAcquire(final long address, final long mask) {
        return UNSAFE.getAndBitwiseAndLongAcquire(null, address, mask);
    }

    @Override
    public long getAndBitwiseAndLongAcquire(final Object base, final long offset, final long mask) {
        return UNSAFE.getAndBitwiseAndLongAcquire(base, offset, mask);
    }

    @Override
    public long getAndBitwiseAndLongRelease(final long address, final long mask) {
        return UNSAFE.getAndBitwiseAndLongRelease(null, address, mask);
    }

    @Override
    public long getAndBitwiseAndLongRelease(final Object base, final long offset, final long mask) {
        return UNSAFE.getAndBitwiseAndLongRelease(base, offset, mask);
    }

    @Override
    public long getAndBitwiseXorLong(final long address, final long mask) {
        return UNSAFE.getAndBitwiseXorLong(null, address, mask);
    }

    @Override
    public long getAndBitwiseXorLong(final Object base, final long offset, final long mask) {
        return UNSAFE.getAndBitwiseXorLong(base, offset, mask);
    }

    @Override
    public long getAndBitwiseXorLongAcquire(final long address, final long mask) {
        return UNSAFE.getAndBitwiseXorLongAcquire(null, address, mask);
    }

    @Override
    public long getAndBitwiseXorLongAcquire(final Object base, final long offset, final long mask) {
        return UNSAFE.getAndBitwiseXorLongAcquire(base, offset, mask);
    }

    @Override
    public long getAndBitwiseXorLongRelease(final long address, final long mask) {
        return UNSAFE.getAndBitwiseXorLongRelease(null, address, mask);
    }

    @Override
    public long getAndBitwiseXorLongRelease(final Object base, final long offset, final long mask) {
        return UNSAFE.getAndBitwiseXorLongRelease(base, offset, mask);
    }

    @Override
    public void copyMemory(final Object sourceBase, final long sourceOffset, final Object destinationBase,
                           final long destinationOffset, final long length) {
        UNSAFE.copyMemory(sourceBase, sourceOffset, destinationBase, destinationOffset, length);
    }

    @Override
    public void setMemory(final Object base, final long offset, final long length, final byte value) {
        UNSAFE.setMemory(base, offset, length, value);
    }
}
