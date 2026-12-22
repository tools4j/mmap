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
package org.tools4j.mmap.core.buffer;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Read and write access to a range of bytes in direct or heap memory, with the byte order, alignment and bounds rules
 * described in {@link MemoryBuffer}; ordered writes and atomic operations follow the rules of ordered access.
 * <p>
 * Expandable buffers ({@link MemoryBuffers#expandableHeap(int)}, {@link MemoryBuffers#expandableDirect(int)}) grow on
 * writes beyond their capacity instead of throwing, or in advance with {@link #ensureCapacity(int)}; reads beyond the
 * capacity throw as for any buffer.
 * <p>
 * Writes through a {@linkplain #isReadOnly() read-only} buffer, such as a {@link MemoryBufferFlyweight} wrapping
 * read-only memory, a slice of it, or a {@linkplain MemoryBuffers#readOnly(MemoryBuffer) read-only view}, throw
 * {@link java.nio.ReadOnlyBufferException}; writes beyond the capacity throw {@link IndexOutOfBoundsException} as for
 * any buffer.
 */
public interface MutableMemoryBuffer extends MemoryBuffer {

    /**
     * Ensures a capacity of at least the given number of bytes, growing an {@linkplain MemoryBinding#EXPANDABLE
     * expandable} buffer if needed, possibly beyond it, as a write beyond the capacity would; does nothing if the
     * capacity is already sufficient, for any buffer. Growing moves the memory, so flyweights wrapping the buffer
     * still see the old memory.
     *
     * @param capacity the capacity needed in bytes
     * @throws IllegalArgumentException if the capacity is negative, or exceeds the maximum capacity of a buffer
     * @throws UnsupportedOperationException if this buffer is too small and not expandable
     */
    void ensureCapacity(int capacity);

    /**
     * Ensures that the given number of bytes at the given index fit into this buffer, as for
     * {@link #ensureCapacity(int) ensureCapacity(index + size)}, e.g. before writing a message at the index.
     *
     * @param index the index of the first byte
     * @param size the number of bytes
     * @throws IndexOutOfBoundsException if the index is negative
     * @throws IllegalArgumentException if the size is negative, or the capacity needed exceeds the maximum capacity of
     *                                  a buffer
     * @throws UnsupportedOperationException if this buffer is too small and not expandable
     */
    void ensureCapacity(int index, int size);

    /**
     * Writes a byte at the given index.
     *
     * @param index the index of the byte
     * @param value the byte to write
     */
    void putByte(int index, byte value);

    /**
     * Writes a short at the given index.
     *
     * @param index the index of the first byte
     * @param value the short to write
     */
    void putShort(int index, short value);

    /**
     * Writes a short at the given index in the given byte order.
     *
     * @param index the index of the first byte
     * @param value the short to write
     * @param byteOrder the byte order of the short in memory
     */
    void putShort(int index, short value, ByteOrder byteOrder);

    /**
     * Writes a char at the given index.
     *
     * @param index the index of the first byte
     * @param value the char to write
     */
    void putChar(int index, char value);

    /**
     * Writes a char at the given index in the given byte order.
     *
     * @param index the index of the first byte
     * @param value the char to write
     * @param byteOrder the byte order of the char in memory
     */
    void putChar(int index, char value, ByteOrder byteOrder);

    /**
     * Writes an int at the given index.
     *
     * @param index the index of the first byte
     * @param value the int to write
     */
    void putInt(int index, int value);

    /**
     * Writes an int at the given index in the given byte order.
     *
     * @param index the index of the first byte
     * @param value the int to write
     * @param byteOrder the byte order of the int in memory
     */
    void putInt(int index, int value, ByteOrder byteOrder);

    /**
     * Writes a long at the given index.
     *
     * @param index the index of the first byte
     * @param value the long to write
     */
    void putLong(int index, long value);

    /**
     * Writes a long at the given index in the given byte order.
     *
     * @param index the index of the first byte
     * @param value the long to write
     * @param byteOrder the byte order of the long in memory
     */
    void putLong(int index, long value, ByteOrder byteOrder);

    /**
     * Writes a float at the given index.
     *
     * @param index the index of the first byte
     * @param value the float to write
     */
    void putFloat(int index, float value);

    /**
     * Writes a float at the given index in the given byte order.
     *
     * @param index the index of the first byte
     * @param value the float to write
     * @param byteOrder the byte order of the float in memory
     */
    void putFloat(int index, float value, ByteOrder byteOrder);

    /**
     * Writes a double at the given index.
     *
     * @param index the index of the first byte
     * @param value the double to write
     */
    void putDouble(int index, double value);

    /**
     * Writes a double at the given index in the given byte order.
     *
     * @param index the index of the first byte
     * @param value the double to write
     * @param byteOrder the byte order of the double in memory
     */
    void putDouble(int index, double value, ByteOrder byteOrder);

    /**
     * Writes an int at the given index with opaque access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param value the int to write
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    void putIntOpaque(int index, int value);

    /**
     * Writes an int at the given index in the given byte order, with opaque access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param value the int to write
     * @param byteOrder the byte order of the int in memory
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    void putIntOpaque(int index, int value, ByteOrder byteOrder);

    /**
     * Writes an int at the given index with release access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param value the int to write
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    void putIntRelease(int index, int value);

    /**
     * Writes an int at the given index in the given byte order, with release access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param value the int to write
     * @param byteOrder the byte order of the int in memory
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    void putIntRelease(int index, int value, ByteOrder byteOrder);

    /**
     * Writes an int at the given index with volatile access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param value the int to write
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    void putIntVolatile(int index, int value);

    /**
     * Writes an int at the given index in the given byte order, with volatile access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param value the int to write
     * @param byteOrder the byte order of the int in memory
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    void putIntVolatile(int index, int value, ByteOrder byteOrder);

    /**
     * Atomically sets the int at the given index to the update value if it equals the expected value, with volatile
     * access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param expectedValue the value expected at the index
     * @param updateValue the value to write if the expected value was found
     * @return true if the value was updated, false if another value was found
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    boolean compareAndSetInt(int index, int expectedValue, int updateValue);

    /**
     * Atomically sets the int at the given index in the given byte order to the update value if it equals the
     * expected value, with volatile access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param expectedValue the value expected at the index
     * @param updateValue the value to write if the expected value was found
     * @param byteOrder the byte order of the int in memory
     * @return true if the value was updated, false if another value was found
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    boolean compareAndSetInt(int index, int expectedValue, int updateValue, ByteOrder byteOrder);

    /**
     * Atomically sets the int at the given index to the update value if it equals the expected value, with volatile
     * access, and returns the value found.
     *
     * @param index the index of the first byte, naturally aligned
     * @param expectedValue the value expected at the index
     * @param updateValue the value to write if the expected value was found
     * @return the value found, equal to the expected value if the value was updated
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    int compareAndExchangeInt(int index, int expectedValue, int updateValue);

    /**
     * Atomically sets the int at the given index in the given byte order to the update value if it equals the
     * expected value, with volatile access, and returns the value found.
     *
     * @param index the index of the first byte, naturally aligned
     * @param expectedValue the value expected at the index
     * @param updateValue the value to write if the expected value was found
     * @param byteOrder the byte order of the int in memory
     * @return the value found, equal to the expected value if the value was updated
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    int compareAndExchangeInt(int index, int expectedValue, int updateValue, ByteOrder byteOrder);

    /**
     * Atomically sets the int at the given index to the update value if it equals the expected value, reading with
     * acquire and writing with plain access, and returns the value found.
     *
     * @param index the index of the first byte, naturally aligned
     * @param expectedValue the value expected at the index
     * @param updateValue the value to write if the expected value was found
     * @return the value found, equal to the expected value if the value was updated
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    int compareAndExchangeIntAcquire(int index, int expectedValue, int updateValue);

    /**
     * Atomically sets the int at the given index in the given byte order to the update value if it equals the
     * expected value, reading with acquire and writing with plain access, and returns the value found.
     *
     * @param index the index of the first byte, naturally aligned
     * @param expectedValue the value expected at the index
     * @param updateValue the value to write if the expected value was found
     * @param byteOrder the byte order of the int in memory
     * @return the value found, equal to the expected value if the value was updated
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    int compareAndExchangeIntAcquire(int index, int expectedValue, int updateValue, ByteOrder byteOrder);

    /**
     * Atomically sets the int at the given index to the update value if it equals the expected value, reading with
     * plain and writing with release access, and returns the value found.
     *
     * @param index the index of the first byte, naturally aligned
     * @param expectedValue the value expected at the index
     * @param updateValue the value to write if the expected value was found
     * @return the value found, equal to the expected value if the value was updated
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    int compareAndExchangeIntRelease(int index, int expectedValue, int updateValue);

    /**
     * Atomically sets the int at the given index in the given byte order to the update value if it equals the
     * expected value, reading with plain and writing with release access, and returns the value found.
     *
     * @param index the index of the first byte, naturally aligned
     * @param expectedValue the value expected at the index
     * @param updateValue the value to write if the expected value was found
     * @param byteOrder the byte order of the int in memory
     * @return the value found, equal to the expected value if the value was updated
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    int compareAndExchangeIntRelease(int index, int expectedValue, int updateValue, ByteOrder byteOrder);

    /**
     * Atomically adds a delta to the int at the given index, with volatile access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param delta the value to add
     * @return the value before adding
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    int getAndAddInt(int index, int delta);

    /**
     * Atomically adds a delta to the int at the given index in the given byte order, with volatile access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param delta the value to add
     * @param byteOrder the byte order of the int in memory
     * @return the value before adding
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    int getAndAddInt(int index, int delta, ByteOrder byteOrder);

    /**
     * Atomically writes an int at the given index, with volatile access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param value the int to write
     * @return the value before writing
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    int getAndSetInt(int index, int value);

    /**
     * Atomically writes an int at the given index in the given byte order, with volatile access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param value the int to write
     * @param byteOrder the byte order of the int in memory
     * @return the value before writing
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    int getAndSetInt(int index, int value, ByteOrder byteOrder);

    /**
     * Atomically sets the int at the given index to its bitwise OR with the mask, with volatile access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to OR with
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    int getAndBitwiseOrInt(int index, int mask);

    /**
     * Atomically sets the int at the given index in the given byte order to its bitwise OR with the mask,
     * with volatile access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to OR with
     * @param byteOrder the byte order of the int in memory
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    int getAndBitwiseOrInt(int index, int mask, ByteOrder byteOrder);

    /**
     * Atomically sets the int at the given index to its bitwise OR with the mask, reading with acquire and writing with
     * plain access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to OR with
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    int getAndBitwiseOrIntAcquire(int index, int mask);

    /**
     * Atomically sets the int at the given index in the given byte order to its bitwise OR with the mask,
     * reading with acquire and writing with plain access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to OR with
     * @param byteOrder the byte order of the int in memory
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    int getAndBitwiseOrIntAcquire(int index, int mask, ByteOrder byteOrder);

    /**
     * Atomically sets the int at the given index to its bitwise OR with the mask, reading with plain and writing with
     * release access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to OR with
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    int getAndBitwiseOrIntRelease(int index, int mask);

    /**
     * Atomically sets the int at the given index in the given byte order to its bitwise OR with the mask,
     * reading with plain and writing with release access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to OR with
     * @param byteOrder the byte order of the int in memory
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    int getAndBitwiseOrIntRelease(int index, int mask, ByteOrder byteOrder);

    /**
     * Atomically sets the int at the given index to its bitwise AND with the mask, with volatile access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to AND with
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    int getAndBitwiseAndInt(int index, int mask);

    /**
     * Atomically sets the int at the given index in the given byte order to its bitwise AND with the mask,
     * with volatile access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to AND with
     * @param byteOrder the byte order of the int in memory
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    int getAndBitwiseAndInt(int index, int mask, ByteOrder byteOrder);

    /**
     * Atomically sets the int at the given index to its bitwise AND with the mask, reading with acquire and writing
     * with plain access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to AND with
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    int getAndBitwiseAndIntAcquire(int index, int mask);

    /**
     * Atomically sets the int at the given index in the given byte order to its bitwise AND with the mask,
     * reading with acquire and writing with plain access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to AND with
     * @param byteOrder the byte order of the int in memory
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    int getAndBitwiseAndIntAcquire(int index, int mask, ByteOrder byteOrder);

    /**
     * Atomically sets the int at the given index to its bitwise AND with the mask, reading with plain and writing with
     * release access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to AND with
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    int getAndBitwiseAndIntRelease(int index, int mask);

    /**
     * Atomically sets the int at the given index in the given byte order to its bitwise AND with the mask,
     * reading with plain and writing with release access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to AND with
     * @param byteOrder the byte order of the int in memory
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    int getAndBitwiseAndIntRelease(int index, int mask, ByteOrder byteOrder);

    /**
     * Atomically sets the int at the given index to its bitwise XOR with the mask, with volatile access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to XOR with
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    int getAndBitwiseXorInt(int index, int mask);

    /**
     * Atomically sets the int at the given index in the given byte order to its bitwise XOR with the mask,
     * with volatile access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to XOR with
     * @param byteOrder the byte order of the int in memory
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    int getAndBitwiseXorInt(int index, int mask, ByteOrder byteOrder);

    /**
     * Atomically sets the int at the given index to its bitwise XOR with the mask, reading with acquire and writing
     * with plain access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to XOR with
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    int getAndBitwiseXorIntAcquire(int index, int mask);

    /**
     * Atomically sets the int at the given index in the given byte order to its bitwise XOR with the mask,
     * reading with acquire and writing with plain access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to XOR with
     * @param byteOrder the byte order of the int in memory
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    int getAndBitwiseXorIntAcquire(int index, int mask, ByteOrder byteOrder);

    /**
     * Atomically sets the int at the given index to its bitwise XOR with the mask, reading with plain and writing with
     * release access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to XOR with
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    int getAndBitwiseXorIntRelease(int index, int mask);

    /**
     * Atomically sets the int at the given index in the given byte order to its bitwise XOR with the mask,
     * reading with plain and writing with release access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to XOR with
     * @param byteOrder the byte order of the int in memory
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the int is not naturally aligned
     */
    int getAndBitwiseXorIntRelease(int index, int mask, ByteOrder byteOrder);

    /**
     * Writes a long at the given index with opaque access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param value the long to write
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    void putLongOpaque(int index, long value);

    /**
     * Writes a long at the given index in the given byte order, with opaque access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param value the long to write
     * @param byteOrder the byte order of the long in memory
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    void putLongOpaque(int index, long value, ByteOrder byteOrder);

    /**
     * Writes a long at the given index with release access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param value the long to write
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    void putLongRelease(int index, long value);

    /**
     * Writes a long at the given index in the given byte order, with release access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param value the long to write
     * @param byteOrder the byte order of the long in memory
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    void putLongRelease(int index, long value, ByteOrder byteOrder);

    /**
     * Writes a long at the given index with volatile access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param value the long to write
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    void putLongVolatile(int index, long value);

    /**
     * Writes a long at the given index in the given byte order, with volatile access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param value the long to write
     * @param byteOrder the byte order of the long in memory
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    void putLongVolatile(int index, long value, ByteOrder byteOrder);

    /**
     * Atomically sets the long at the given index to the update value if it equals the expected value, with volatile
     * access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param expectedValue the value expected at the index
     * @param updateValue the value to write if the expected value was found
     * @return true if the value was updated, false if another value was found
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    boolean compareAndSetLong(int index, long expectedValue, long updateValue);

    /**
     * Atomically sets the long at the given index in the given byte order to the update value if it equals the
     * expected value, with volatile access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param expectedValue the value expected at the index
     * @param updateValue the value to write if the expected value was found
     * @param byteOrder the byte order of the long in memory
     * @return true if the value was updated, false if another value was found
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    boolean compareAndSetLong(int index, long expectedValue, long updateValue, ByteOrder byteOrder);

    /**
     * Atomically sets the long at the given index to the update value if it equals the expected value, with volatile
     * access, and returns the value found.
     *
     * @param index the index of the first byte, naturally aligned
     * @param expectedValue the value expected at the index
     * @param updateValue the value to write if the expected value was found
     * @return the value found, equal to the expected value if the value was updated
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    long compareAndExchangeLong(int index, long expectedValue, long updateValue);

    /**
     * Atomically sets the long at the given index in the given byte order to the update value if it equals the
     * expected value, with volatile access, and returns the value found.
     *
     * @param index the index of the first byte, naturally aligned
     * @param expectedValue the value expected at the index
     * @param updateValue the value to write if the expected value was found
     * @param byteOrder the byte order of the long in memory
     * @return the value found, equal to the expected value if the value was updated
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    long compareAndExchangeLong(int index, long expectedValue, long updateValue, ByteOrder byteOrder);

    /**
     * Atomically sets the long at the given index to the update value if it equals the expected value, reading with
     * acquire and writing with plain access, and returns the value found.
     *
     * @param index the index of the first byte, naturally aligned
     * @param expectedValue the value expected at the index
     * @param updateValue the value to write if the expected value was found
     * @return the value found, equal to the expected value if the value was updated
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    long compareAndExchangeLongAcquire(int index, long expectedValue, long updateValue);

    /**
     * Atomically sets the long at the given index in the given byte order to the update value if it equals the
     * expected value, reading with acquire and writing with plain access, and returns the value found.
     *
     * @param index the index of the first byte, naturally aligned
     * @param expectedValue the value expected at the index
     * @param updateValue the value to write if the expected value was found
     * @param byteOrder the byte order of the long in memory
     * @return the value found, equal to the expected value if the value was updated
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    long compareAndExchangeLongAcquire(int index, long expectedValue, long updateValue, ByteOrder byteOrder);

    /**
     * Atomically sets the long at the given index to the update value if it equals the expected value, reading with
     * plain and writing with release access, and returns the value found.
     *
     * @param index the index of the first byte, naturally aligned
     * @param expectedValue the value expected at the index
     * @param updateValue the value to write if the expected value was found
     * @return the value found, equal to the expected value if the value was updated
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    long compareAndExchangeLongRelease(int index, long expectedValue, long updateValue);

    /**
     * Atomically sets the long at the given index in the given byte order to the update value if it equals the
     * expected value, reading with plain and writing with release access, and returns the value found.
     *
     * @param index the index of the first byte, naturally aligned
     * @param expectedValue the value expected at the index
     * @param updateValue the value to write if the expected value was found
     * @param byteOrder the byte order of the long in memory
     * @return the value found, equal to the expected value if the value was updated
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    long compareAndExchangeLongRelease(int index, long expectedValue, long updateValue, ByteOrder byteOrder);

    /**
     * Atomically adds a delta to the long at the given index, with volatile access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param delta the value to add
     * @return the value before adding
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    long getAndAddLong(int index, long delta);

    /**
     * Atomically adds a delta to the long at the given index in the given byte order, with volatile access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param delta the value to add
     * @param byteOrder the byte order of the long in memory
     * @return the value before adding
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    long getAndAddLong(int index, long delta, ByteOrder byteOrder);

    /**
     * Atomically writes a long at the given index, with volatile access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param value the long to write
     * @return the value before writing
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    long getAndSetLong(int index, long value);

    /**
     * Atomically writes a long at the given index in the given byte order, with volatile access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param value the long to write
     * @param byteOrder the byte order of the long in memory
     * @return the value before writing
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    long getAndSetLong(int index, long value, ByteOrder byteOrder);

    /**
     * Atomically sets the long at the given index to its bitwise OR with the mask, with volatile access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to OR with
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    long getAndBitwiseOrLong(int index, long mask);

    /**
     * Atomically sets the long at the given index in the given byte order to its bitwise OR with the mask,
     * with volatile access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to OR with
     * @param byteOrder the byte order of the long in memory
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    long getAndBitwiseOrLong(int index, long mask, ByteOrder byteOrder);

    /**
     * Atomically sets the long at the given index to its bitwise OR with the mask, reading with acquire and writing
     * with plain access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to OR with
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    long getAndBitwiseOrLongAcquire(int index, long mask);

    /**
     * Atomically sets the long at the given index in the given byte order to its bitwise OR with the mask,
     * reading with acquire and writing with plain access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to OR with
     * @param byteOrder the byte order of the long in memory
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    long getAndBitwiseOrLongAcquire(int index, long mask, ByteOrder byteOrder);

    /**
     * Atomically sets the long at the given index to its bitwise OR with the mask, reading with plain and writing with
     * release access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to OR with
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    long getAndBitwiseOrLongRelease(int index, long mask);

    /**
     * Atomically sets the long at the given index in the given byte order to its bitwise OR with the mask,
     * reading with plain and writing with release access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to OR with
     * @param byteOrder the byte order of the long in memory
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    long getAndBitwiseOrLongRelease(int index, long mask, ByteOrder byteOrder);

    /**
     * Atomically sets the long at the given index to its bitwise AND with the mask, with volatile access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to AND with
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    long getAndBitwiseAndLong(int index, long mask);

    /**
     * Atomically sets the long at the given index in the given byte order to its bitwise AND with the mask,
     * with volatile access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to AND with
     * @param byteOrder the byte order of the long in memory
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    long getAndBitwiseAndLong(int index, long mask, ByteOrder byteOrder);

    /**
     * Atomically sets the long at the given index to its bitwise AND with the mask, reading with acquire and writing
     * with plain access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to AND with
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    long getAndBitwiseAndLongAcquire(int index, long mask);

    /**
     * Atomically sets the long at the given index in the given byte order to its bitwise AND with the mask,
     * reading with acquire and writing with plain access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to AND with
     * @param byteOrder the byte order of the long in memory
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    long getAndBitwiseAndLongAcquire(int index, long mask, ByteOrder byteOrder);

    /**
     * Atomically sets the long at the given index to its bitwise AND with the mask, reading with plain and writing with
     * release access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to AND with
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    long getAndBitwiseAndLongRelease(int index, long mask);

    /**
     * Atomically sets the long at the given index in the given byte order to its bitwise AND with the mask,
     * reading with plain and writing with release access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to AND with
     * @param byteOrder the byte order of the long in memory
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    long getAndBitwiseAndLongRelease(int index, long mask, ByteOrder byteOrder);

    /**
     * Atomically sets the long at the given index to its bitwise XOR with the mask, with volatile access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to XOR with
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    long getAndBitwiseXorLong(int index, long mask);

    /**
     * Atomically sets the long at the given index in the given byte order to its bitwise XOR with the mask,
     * with volatile access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to XOR with
     * @param byteOrder the byte order of the long in memory
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    long getAndBitwiseXorLong(int index, long mask, ByteOrder byteOrder);

    /**
     * Atomically sets the long at the given index to its bitwise XOR with the mask, reading with acquire and writing
     * with plain access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to XOR with
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    long getAndBitwiseXorLongAcquire(int index, long mask);

    /**
     * Atomically sets the long at the given index in the given byte order to its bitwise XOR with the mask,
     * reading with acquire and writing with plain access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to XOR with
     * @param byteOrder the byte order of the long in memory
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    long getAndBitwiseXorLongAcquire(int index, long mask, ByteOrder byteOrder);

    /**
     * Atomically sets the long at the given index to its bitwise XOR with the mask, reading with plain and writing with
     * release access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to XOR with
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    long getAndBitwiseXorLongRelease(int index, long mask);

    /**
     * Atomically sets the long at the given index in the given byte order to its bitwise XOR with the mask,
     * reading with plain and writing with release access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param mask the mask to XOR with
     * @param byteOrder the byte order of the long in memory
     * @return the value before the update
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the long is not naturally aligned
     */
    long getAndBitwiseXorLongRelease(int index, long mask, ByteOrder byteOrder);

    /**
     * Writes a byte at the given index with opaque access.
     *
     * @param index the index of the byte
     * @param value the byte to write
     */
    void putByteOpaque(int index, byte value);

    /**
     * Writes a byte at the given index with release access.
     *
     * @param index the index of the byte
     * @param value the byte to write
     */
    void putByteRelease(int index, byte value);

    /**
     * Writes a byte at the given index with volatile access.
     *
     * @param index the index of the byte
     * @param value the byte to write
     */
    void putByteVolatile(int index, byte value);

    /**
     * Writes a short at the given index with opaque access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param value the short to write
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the short is not naturally aligned
     */
    void putShortOpaque(int index, short value);

    /**
     * Writes a short at the given index in the given byte order, with opaque access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param value the short to write
     * @param byteOrder the byte order of the short in memory
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the short is not naturally aligned
     */
    void putShortOpaque(int index, short value, ByteOrder byteOrder);

    /**
     * Writes a short at the given index with release access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param value the short to write
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the short is not naturally aligned
     */
    void putShortRelease(int index, short value);

    /**
     * Writes a short at the given index in the given byte order, with release access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param value the short to write
     * @param byteOrder the byte order of the short in memory
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the short is not naturally aligned
     */
    void putShortRelease(int index, short value, ByteOrder byteOrder);

    /**
     * Writes a short at the given index with volatile access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param value the short to write
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the short is not naturally aligned
     */
    void putShortVolatile(int index, short value);

    /**
     * Writes a short at the given index in the given byte order, with volatile access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param value the short to write
     * @param byteOrder the byte order of the short in memory
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the short is not naturally aligned
     */
    void putShortVolatile(int index, short value, ByteOrder byteOrder);

    /**
     * Writes a char at the given index with opaque access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param value the char to write
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the char is not naturally aligned
     */
    void putCharOpaque(int index, char value);

    /**
     * Writes a char at the given index in the given byte order, with opaque access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param value the char to write
     * @param byteOrder the byte order of the char in memory
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the char is not naturally aligned
     */
    void putCharOpaque(int index, char value, ByteOrder byteOrder);

    /**
     * Writes a char at the given index with release access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param value the char to write
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the char is not naturally aligned
     */
    void putCharRelease(int index, char value);

    /**
     * Writes a char at the given index in the given byte order, with release access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param value the char to write
     * @param byteOrder the byte order of the char in memory
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the char is not naturally aligned
     */
    void putCharRelease(int index, char value, ByteOrder byteOrder);

    /**
     * Writes a char at the given index with volatile access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param value the char to write
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the char is not naturally aligned
     */
    void putCharVolatile(int index, char value);

    /**
     * Writes a char at the given index in the given byte order, with volatile access.
     *
     * @param index the index of the first byte, naturally aligned
     * @param value the char to write
     * @param byteOrder the byte order of the char in memory
     * @throws UnsupportedOperationException if this buffer's memory is backed by a {@code byte[]}
     * @throws IllegalStateException if the address of the char is not naturally aligned
     */
    void putCharVolatile(int index, char value, ByteOrder byteOrder);

    /**
     * Copies a whole array to this buffer.
     *
     * @param index the index of the first byte to write in this buffer
     * @param source the array to copy
     */
    void putBytes(int index, byte[] source);

    /**
     * Copies bytes from an array to this buffer.
     *
     * @param index the index of the first byte to write in this buffer
     * @param source the array to copy from
     * @param sourceOffset the offset of the first byte in the array
     * @param length the number of bytes to copy
     */
    void putBytes(int index, byte[] source, int sourceOffset, int length);

    /**
     * Copies bytes from another buffer, or from another range of this buffer, to this buffer.
     *
     * @param index the index of the first byte to write in this buffer
     * @param source the buffer to copy from
     * @param sourceIndex the index of the first byte in the source buffer
     * @param length the number of bytes to copy
     */
    void putBytes(int index, MemoryBuffer source, int sourceIndex, int length);

    /**
     * Copies bytes from a {@code ByteBuffer} at an absolute offset to this buffer, leaving its position unchanged.
     *
     * @param index the index of the first byte to write in this buffer
     * @param source the byte buffer to copy from, direct or heap, possibly read-only
     * @param sourceOffset the absolute offset of the first byte in the byte buffer
     * @param length the number of bytes to copy
     */
    void putBytes(int index, ByteBuffer source, int sourceOffset, int length);

    /**
     * Copies bytes from a {@code ByteBuffer} at its position to this buffer, and advances its position by the number
     * of bytes copied.
     *
     * @param index the index of the first byte to write in this buffer
     * @param source the byte buffer to copy from, direct or heap, possibly read-only
     * @param length the number of bytes to copy, at most the byte buffer's remaining bytes
     */
    void putBytes(int index, ByteBuffer source, int length);

    /**
     * Sets a range of bytes to a value.
     *
     * @param index the index of the first byte to set
     * @param length the number of bytes to set
     * @param value the value to set the bytes to
     */
    void setMemory(int index, int length, byte value);

    /**
     * Writes characters as ISO-8859-1 (Latin-1) text to this buffer, one byte per character, without a length
     * prefix; characters beyond {@code U+00FF}, including each half of a surrogate pair, are written as {@code '?'}.
     * Text of ASCII characters only is written as ASCII text.
     *
     * @param index the index of the first byte to write
     * @param value the characters to write
     * @return the number of bytes written, the length of the characters
     */
    int putTextLatin1(int index, CharSequence value);

    /**
     * Writes a range of characters as ISO-8859-1 (Latin-1) text to this buffer, one byte per character, without a
     * length prefix; characters beyond {@code U+00FF}, including each half of a surrogate pair, are written as
     * {@code '?'}. Text of ASCII characters only is written as ASCII text.
     *
     * @param index the index of the first byte to write
     * @param value the characters to write from
     * @param valueOffset the index of the first character to write
     * @param length the number of characters to write
     * @return the number of bytes written, the length
     */
    int putTextLatin1(int index, CharSequence value, int valueOffset, int length);

    /**
     * Encodes characters as UTF-8 text to this buffer, without a length prefix; unpaired surrogates are encoded as
     * {@code '?'}, as the JDK does. {@link org.tools4j.mmap.core.text.Utf8#length(CharSequence)} tells the number
     * of bytes beforehand.
     *
     * @param index the index of the first byte to write
     * @param value the characters to encode
     * @return the number of bytes written
     */
    int putTextUtf8(int index, CharSequence value);

    /**
     * Encodes a range of characters as UTF-8 text to this buffer, without a length prefix; unpaired surrogates are
     * encoded as {@code '?'}, as the JDK does. {@link org.tools4j.mmap.core.text.Utf8#length(CharSequence, int,
     * int)} tells the number of bytes beforehand.
     *
     * @param index the index of the first byte to write
     * @param value the characters to encode from
     * @param valueOffset the index of the first character to encode
     * @param length the number of characters to encode
     * @return the number of bytes written
     */
    int putTextUtf8(int index, CharSequence value, int valueOffset, int length);
}
