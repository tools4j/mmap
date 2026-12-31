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

import org.tools4j.mmap.core.buffer.impl.MemoryBufferImpl;

import java.nio.ByteBuffer;

/**
 * Creates buffers and flyweights:
 * <table class="striped">
 *     <caption>Buffers by memory</caption>
 *     <thead>
 *     <tr><th scope="col">Factory</th><th scope="col">Memory</th><th scope="col">Binding</th>
 *         <th scope="col">Ordered access and atomics</th></tr>
 *     </thead>
 *     <tbody>
 *     <tr><th scope="row">{@link #allocateHeap(int) allocateHeap(..)}</th><td>new {@code long[]}</td>
 *         <td>{@link MemoryBinding#FIXED FIXED}</td><td>yes</td></tr>
 *     <tr><th scope="row">{@link #allocateDirect(int) allocateDirect(..)}</th><td>new direct memory, aligned</td>
 *         <td>{@code FIXED}</td><td>yes</td></tr>
 *     <tr><th scope="row">{@link #wrap(long[]) wrap(long[], ..)}</th><td>existing {@code long[]}</td>
 *         <td>{@code FIXED}</td><td>yes</td></tr>
 *     <tr><th scope="row">{@link #wrap(byte[]) wrap(byte[], ..)}</th><td>existing {@code byte[]}</td>
 *         <td>{@code FIXED}</td><td>single bytes only</td></tr>
 *     <tr><th scope="row">{@link #wrap(ByteBuffer) wrap(ByteBuffer, ..)}</th><td>existing byte buffer</td>
 *         <td>{@code FIXED}</td><td>direct: where aligned; heap: single bytes only</td></tr>
 *     <tr><th scope="row">{@link #expandableHeap(int) expandableHeap(..)}</th><td>new {@code long[]}, growing</td>
 *         <td>{@link MemoryBinding#EXPANDABLE EXPANDABLE}</td><td>yes</td></tr>
 *     <tr><th scope="row">{@link #expandableDirect(int) expandableDirect(..)}</th>
 *         <td>new direct memory, aligned, growing</td><td>{@code EXPANDABLE}</td><td>yes</td></tr>
 *     <tr><th scope="row">{@link #mirrored(int, int) mirrored(..)}</th><td>new direct memory, mapped several
 *         times one after the other</td><td>{@code FIXED}</td><td>yes</td></tr>
 *     <tr><th scope="row">{@link #slice(MemoryBuffer, int, int) slice(..)}</th><td>a range of another buffer's
 *         memory, shared</td><td>{@code FIXED}</td><td>as the other buffer</td></tr>
 *     <tr><th scope="row">{@link #readOnly(MemoryBuffer) readOnly(..)}</th><td>another buffer's memory or a range,
 *         shared, read-only</td><td>{@code FIXED}</td><td>reads as the other buffer</td></tr>
 *     <tr><th scope="row">{@link #copyOf(MemoryBuffer) copyOf(..)}</th><td>new, of the same kind, a copy of another
 *         buffer or a range</td><td>{@code FIXED}</td><td>yes</td></tr>
 *     <tr><th scope="row">{@link #flyweight()}</th><td>any, wrapped as often as needed without allocating</td>
 *         <td>{@link MemoryBinding#WRAPPABLE WRAPPABLE}</td><td>as the wrapped memory</td></tr>
 *     <tr><th scope="row">{@link #EMPTY}</th><td>none, capacity 0, shareable</td>
 *         <td>{@code FIXED}</td><td>n/a</td></tr>
 *     </tbody>
 * </table>
 * <p>
 * The factories with a range, alignment or capacity overload are listed once; see each for its variants.
 * All buffers are instances of one internal class, so that call sites using them stay monomorphic, whatever memory
 * they access. Which mechanism accesses the memory is chosen once per JVM, see {@link MemoryAccessMode}. Only
 * flyweights can be wrapped and unwrapped: the other buffers throw {@link UnsupportedOperationException}, even when
 * cast to {@link MemoryBufferFlyweight}.
 */
public enum MemoryBuffers {
    ;

    /** The null address, invalid for direct memory. */
    public static final long NULL_ADDRESS = 0;

    /**
     * A {@linkplain MemoryBinding#FIXED fixed} buffer with capacity 0, which cannot be wrapped, not even after a cast
     * to {@link MemoryBufferFlyweight}, so that it can be shared, e.g. as the buffer of something not ready for data
     * access.
     */
    public static final MutableMemoryBuffer EMPTY = MemoryBufferImpl.empty();

    /**
     * Returns a new {@linkplain MemoryBinding#WRAPPABLE wrappable} flyweight, initially wrapping no memory, see
     * {@link MemoryBufferFlyweight#unwrap()}.
     *
     * @return the flyweight
     */
    public static MemoryBufferFlyweight flyweight() {
        return MemoryBufferImpl.flyweight();
    }

    /**
     * Allocates a {@linkplain MemoryBinding#FIXED fixed} heap buffer backed by a {@code long[]}, which supports ordered
     * access and atomic operations.
     *
     * @param capacity the capacity in bytes, rounded up to a multiple of 8 for the array, but not for the buffer
     * @return the buffer, zeroed
     */
    public static MutableMemoryBuffer allocateHeap(final int capacity) {
        return MemoryBufferImpl.allocateHeap(capacity);
    }

    /**
     * Returns a new {@linkplain MemoryBinding#FIXED fixed} heap buffer over an existing {@code long[]}, sharing it
     * without copying, which supports ordered access and atomic operations like an {@linkplain #allocateHeap(int)
     * allocated} heap buffer.
     * <p>
     * Unlike wrapping a flyweight, this allocates: the buffer, and for some memory access mechanisms its view of the
     * array. To access ranges of the array without allocating, wrap flyweights around the returned buffer.
     *
     * @param array the array, with a capacity of 8 bytes per element
     * @return the buffer
     * @throws IllegalArgumentException if the array has more than {@code Integer.MAX_VALUE / 8} elements
     */
    public static MutableMemoryBuffer wrap(final long[] array) {
        return MemoryBufferImpl.wrap(array, 0, array.length);
    }

    /**
     * Returns a new {@linkplain MemoryBinding#FIXED fixed} heap buffer over a range of elements of an existing
     * {@code long[]}, sharing it without copying, which supports ordered access and atomic operations like an
     * {@linkplain #allocateHeap(int) allocated} heap buffer. Index 0 of the buffer is the first byte of element
     * {@code offset}, and the capacity is 8 bytes per element.
     * <p>
     * Unlike wrapping a flyweight, this allocates: the buffer, and for some memory access mechanisms its view of the
     * array. To access ranges of the array without allocating, also ranges not starting at an element, wrap
     * flyweights around the returned buffer.
     *
     * @param array the array
     * @param offset the index of the first element
     * @param length the number of elements
     * @return the buffer
     * @throws IndexOutOfBoundsException if the range is not within the array
     * @throws IllegalArgumentException if the range has more than {@code Integer.MAX_VALUE / 8} elements
     */
    public static MutableMemoryBuffer wrap(final long[] array, final int offset, final int length) {
        return MemoryBufferImpl.wrap(array, offset, length);
    }

    /**
     * Returns a new {@linkplain MemoryBinding#FIXED fixed} heap buffer over an existing {@code byte[]}, sharing it
     * without copying. Ordered access and atomic operations on values of more than one byte throw
     * {@link UnsupportedOperationException}, since the elements of a {@code byte[]} have no guaranteed alignment; for
     * them, use {@link #wrap(long[])} or {@link #allocateHeap(int)}.
     * <p>
     * Unlike wrapping a flyweight, this allocates the buffer. To access ranges of the array without allocating, wrap
     * a {@link #flyweight()} around it.
     *
     * @param array the array
     * @return the buffer
     */
    public static MutableMemoryBuffer wrap(final byte[] array) {
        return MemoryBufferImpl.wrapArray(array, 0, array.length);
    }

    /**
     * Returns a new {@linkplain MemoryBinding#FIXED fixed} heap buffer over a range of an existing {@code byte[]},
     * sharing it without copying, with plain access only like {@link #wrap(byte[])}. Index 0 of the buffer is element
     * {@code offset} of the array.
     * <p>
     * Unlike wrapping a flyweight, this allocates the buffer. To access ranges of the array without allocating, wrap
     * a {@link #flyweight()} around it.
     *
     * @param array the array
     * @param offset the index of the first byte
     * @param length the number of bytes
     * @return the buffer
     * @throws IndexOutOfBoundsException if the range is not within the array
     */
    public static MutableMemoryBuffer wrap(final byte[] array, final int offset, final int length) {
        return MemoryBufferImpl.wrapArray(array, offset, length);
    }

    /**
     * Returns a new {@linkplain MemoryBinding#FIXED fixed} buffer over an existing {@code ByteBuffer}, sharing its
     * memory without copying, from 0 to its capacity, ignoring its position, limit and byte order; see
     * {@link #wrap(ByteBuffer, int, int)}.
     *
     * @param buffer the byte buffer
     * @return the buffer
     * @throws IllegalArgumentException for a heap byte buffer over memory other than a {@code byte[]}, such as a
     *                                  view of a {@code MemorySegment} of other heap memory
     */
    public static MutableMemoryBuffer wrap(final ByteBuffer buffer) {
        return MemoryBufferImpl.wrapByteBuffer(buffer, 0, buffer.capacity());
    }

    /**
     * Returns a new {@linkplain MemoryBinding#FIXED fixed} buffer over a range of an existing {@code ByteBuffer},
     * sharing its memory without copying, at an absolute offset, ignoring its position, limit and byte order. Index 0
     * of the buffer is byte {@code offset} of the byte buffer.
     * <ul>
     *     <li>The buffer is {@linkplain MemoryBuffer#isReadOnly() read-only} if the byte buffer is: writes throw
     *     {@link java.nio.ReadOnlyBufferException}, as the return type cannot tell.</li>
     *     <li>Over a direct byte buffer, ordered access and atomic operations are supported where the value is
     *     naturally aligned, which depends on the address of the byte buffer, see {@link MemoryBuffer#alignment()};
     *     over a heap byte buffer, they throw {@link UnsupportedOperationException} for values of more than one byte,
     *     as for a {@linkplain #wrap(byte[]) byte array}.</li>
     *     <li>The buffer keeps a reference to the byte buffer, so that its memory stays valid as long as the buffer
     *     is referenced.</li>
     * </ul>
     * <p>
     * Unlike wrapping a flyweight, this allocates the buffer, and with {@linkplain MemoryAccessMode#FFM FFM} memory
     * access, unless {@code java.nio} is opened to mmap-core, a memory segment to find the byte buffer's memory. To
     * access byte buffers without allocating, wrap a {@link #flyweight()} around them.
     *
     * @param buffer the byte buffer
     * @param offset the index of the first byte
     * @param length the number of bytes
     * @return the buffer
     * @throws IndexOutOfBoundsException if the range is not within the capacity of the byte buffer
     * @throws IllegalArgumentException  for a heap byte buffer over memory other than a {@code byte[]}, such as a
     *                                   view of a {@code MemorySegment} of other heap memory
     */
    public static MutableMemoryBuffer wrap(final ByteBuffer buffer, final int offset, final int length) {
        return MemoryBufferImpl.wrapByteBuffer(buffer, offset, length);
    }

    /**
     * Returns a new {@linkplain MemoryBinding#FIXED fixed} buffer over a range of another buffer's memory, sharing it
     * without copying, as a view of a record within a larger buffer, for instance. Index 0 of the buffer is byte
     * {@code index} of the other buffer.
     * <ul>
     *     <li>The buffer is {@linkplain MemoryBuffer#isReadOnly() read-only} if the other buffer is: writes throw
     *     {@link java.nio.ReadOnlyBufferException}, as the return type cannot tell.</li>
     *     <li>Ordered access and atomic operations are supported where the other buffer supports them.</li>
     *     <li>The buffer shares the other buffer's memory as it is now, not the buffer itself: if an
     *     {@linkplain MemoryBinding#EXPANDABLE expandable} buffer grows later, the slice still shares its old memory,
     *     and if a {@linkplain #flyweight() flyweight} wraps other memory later, the slice does not follow. A slice of
     *     a flyweight over memory that is released, such as a mapping that moves or is closed, must not be accessed
     *     any more: accessing it may crash the JVM.</li>
     *     <li>The buffer keeps a reference to the other buffer's memory, such as its array or byte buffer, so that it
     *     stays valid as long as the slice is referenced.</li>
     * </ul>
     * <p>
     * Unlike wrapping a flyweight, this allocates the buffer. To access ranges of a buffer without allocating, wrap a
     * {@link #flyweight()} around it.
     *
     * @param buffer the buffer whose memory to share
     * @param index  the index of the first byte in the other buffer
     * @param length the number of bytes
     * @return the buffer
     * @throws IndexOutOfBoundsException if the range is not within the capacity of the other buffer
     * @throws IllegalArgumentException  if the other buffer is not created by {@link MemoryBuffers}, such as a test
     *                                   double, whose memory is unknown
     */
    public static MutableMemoryBuffer slice(final MutableMemoryBuffer buffer, final int index, final int length) {
        return MemoryBufferImpl.slice(buffer, index, length);
    }

    /**
     * Returns a new {@linkplain MemoryBinding#FIXED fixed} buffer over a range of another buffer's memory, sharing it
     * without copying, read-only if the other buffer is; see {@link #slice(MutableMemoryBuffer, int, int)}.
     *
     * @param buffer the buffer whose memory to share
     * @param index  the index of the first byte in the other buffer
     * @param length the number of bytes
     * @return the buffer
     * @throws IndexOutOfBoundsException if the range is not within the capacity of the other buffer
     * @throws IllegalArgumentException  if the other buffer is not created by {@link MemoryBuffers}, such as a test
     *                                   double, whose memory is unknown
     */
    public static MemoryBuffer slice(final MemoryBuffer buffer, final int index, final int length) {
        return MemoryBufferImpl.slice(buffer, index, length);
    }

    /**
     * Returns a new {@linkplain MemoryBinding#FIXED fixed} {@linkplain MemoryBuffer#isReadOnly() read-only} buffer
     * over another buffer's memory as a whole, sharing it without copying, so that code it is passed to cannot write
     * through it, not even after a cast to {@link MutableMemoryBuffer}: writes throw
     * {@link java.nio.ReadOnlyBufferException}. Like {@link MemoryBuffer#address()}, its
     * {@link MemoryBuffer#byteArray() byteArray()}, {@link MemoryBuffer#longArray() longArray()} and
     * {@link MemoryBuffer#byteBuffer() byteBuffer()} return the object holding the memory, through which it remains
     * writable; see {@link #readOnly(MemoryBuffer, int, int)}.
     *
     * @param buffer the buffer whose memory to share
     * @return the buffer
     * @throws IllegalArgumentException if the other buffer is not created by {@link MemoryBuffers}, such as a test
     *                                  double, whose memory is unknown
     */
    public static MemoryBuffer readOnly(final MemoryBuffer buffer) {
        return MemoryBufferImpl.readOnly(buffer, 0, buffer.capacity());
    }

    /**
     * Returns a new {@linkplain MemoryBinding#FIXED fixed} {@linkplain MemoryBuffer#isReadOnly() read-only} buffer
     * over a range of another buffer's memory, sharing it without copying, so that code it is passed to cannot write
     * through it, not even after a cast to {@link MutableMemoryBuffer}: writes throw
     * {@link java.nio.ReadOnlyBufferException}. Index 0 of the buffer is byte {@code index} of the other buffer. Like
     * {@link MemoryBuffer#address()}, its {@link MemoryBuffer#byteArray() byteArray()},
     * {@link MemoryBuffer#longArray() longArray()} and {@link MemoryBuffer#byteBuffer() byteBuffer()} return the object
     * holding the memory, through which it remains writable.
     * <p>
     * The buffer is a view, not a copy: writes through the other buffer are visible in it. Like a
     * {@linkplain #slice(MemoryBuffer, int, int) slice}, it shares the other buffer's memory as it is now, keeps a
     * reference to it, and supports ordered reads where the other buffer supports them; for a read-only copy, use
     * {@code readOnly(copyOf(..))}.
     * <p>
     * This allocates the buffer.
     *
     * @param buffer the buffer whose memory to share
     * @param index  the index of the first byte in the other buffer
     * @param length the number of bytes
     * @return the buffer
     * @throws IndexOutOfBoundsException if the range is not within the capacity of the other buffer
     * @throws IllegalArgumentException  if the other buffer is not created by {@link MemoryBuffers}, such as a test
     *                                   double, whose memory is unknown
     */
    public static MemoryBuffer readOnly(final MemoryBuffer buffer, final int index, final int length) {
        return MemoryBufferImpl.readOnly(buffer, index, length);
    }

    /**
     * Returns a new {@linkplain MemoryBinding#FIXED fixed} buffer with a copy of another buffer as a whole; see
     * {@link #copyOf(MemoryBuffer, int, int)}.
     *
     * @param buffer the buffer to copy
     * @return the buffer
     */
    public static MutableMemoryBuffer copyOf(final MemoryBuffer buffer) {
        return MemoryBufferImpl.copyOf(buffer, 0, buffer.capacity());
    }

    /**
     * Returns a new {@linkplain MemoryBinding#FIXED fixed} buffer with a copy of a range of another buffer, of any
     * implementation, in the same kind of memory: direct memory aligned to 8 bytes like an
     * {@linkplain #allocateDirect(int) allocated} direct buffer if the other buffer is
     * {@linkplain MemoryBuffer#isDirect() direct}, else heap memory backed by a {@code long[]} like an
     * {@linkplain #allocateHeap(int) allocated} heap buffer, so that the copy supports ordered access and atomic
     * operations, also of a {@code byte[]} or a range that is not aligned. The copy is writable, also of a read-only
     * buffer, since its memory is new; for a read-only copy, use {@code readOnly(copyOf(..))}.
     * <p>
     * This allocates the buffer and its memory.
     *
     * @param buffer the buffer to copy from
     * @param index  the index of the first byte in the other buffer
     * @param length the number of bytes
     * @return the buffer
     * @throws IndexOutOfBoundsException if the range is not within the capacity of the other buffer
     */
    public static MutableMemoryBuffer copyOf(final MemoryBuffer buffer, final int index, final int length) {
        return MemoryBufferImpl.copyOf(buffer, index, length);
    }

    /**
     * Allocates a {@linkplain MemoryBinding#FIXED fixed} direct buffer whose first byte is aligned to 8 bytes, as
     * ordered access to longs needs, freed by the garbage collector once the buffer is no longer referenced.
     * <p>
     * Allocates the capacity, since the system allocator aligns memory to 16 bytes on 64-bit platforms; otherwise it
     * allocates again with 7 bytes more, leaving the first allocation to the garbage collector.
     *
     * @param capacity the capacity in bytes
     * @return the buffer, zeroed
     */
    public static MutableMemoryBuffer allocateDirect(final int capacity) {
        return MemoryBufferImpl.allocateDirect(capacity);
    }

    /**
     * Allocates a {@linkplain MemoryBinding#FIXED fixed} direct buffer whose first byte is aligned to the given
     * alignment, e.g. to a cache line, so that padding keeps values written by different threads on different cache
     * lines, or to a page, freed by the garbage collector once the buffer is no longer referenced.
     * <p>
     * Allocates {@code alignment - 1} bytes more than the capacity for an alignment above 16; up to 16, which the
     * system allocator provides on 64-bit platforms, it allocates the capacity, and otherwise allocates again with
     * {@code alignment - 1} bytes more, leaving the first allocation to the garbage collector.
     *
     * @param capacity the capacity in bytes
     * @param alignment the alignment in bytes, a positive multiple of 8, the alignment of all direct buffers
     * @return the buffer, zeroed
     * @throws IllegalArgumentException if the alignment is not a positive multiple of 8, or the capacity is
     *                                  negative or too large to allocate with the alignment
     */
    public static MutableMemoryBuffer allocateDirect(final int capacity, final int alignment) {
        return MemoryBufferImpl.allocateDirect(capacity, alignment);
    }

    /**
     * Allocates an {@linkplain MemoryBinding#EXPANDABLE expandable} heap buffer backed by a {@code long[]}, growing on
     * writes beyond its capacity.
     *
     * @param initialCapacity the initial capacity in bytes
     * @return the buffer, zeroed
     */
    public static MutableMemoryBuffer expandableHeap(final int initialCapacity) {
        return MemoryBufferImpl.expandableHeap(initialCapacity);
    }

    /**
     * Allocates an {@linkplain MemoryBinding#EXPANDABLE expandable} direct buffer aligned to 8 bytes, also after
     * growing, growing on writes beyond its capacity; growing moves its memory, so flyweights wrapping it see the old
     * memory. Allocates like {@link #allocateDirect(int)}, initially and on each growth.
     *
     * @param initialCapacity the initial capacity in bytes
     * @return the buffer, zeroed
     */
    public static MutableMemoryBuffer expandableDirect(final int initialCapacity) {
        return MemoryBufferImpl.expandableDirect(initialCapacity);
    }

    /**
     * Allocates an {@linkplain MemoryBinding#EXPANDABLE expandable} direct buffer whose first byte is aligned to the
     * given alignment, also after growing, e.g. to a cache line, growing on writes beyond its capacity; growing moves
     * its memory, so flyweights wrapping it see the old memory.
     * <p>
     * Allocates like {@link #allocateDirect(int, int)}, initially and on each growth.
     *
     * @param initialCapacity the initial capacity in bytes
     * @param alignment the alignment in bytes, a positive multiple of 8, the alignment of all direct buffers
     * @return the buffer, zeroed
     * @throws IllegalArgumentException if the alignment is not a positive multiple of 8, or the initial
     *                                  capacity is negative or too large to allocate with the alignment
     */
    public static MutableMemoryBuffer expandableDirect(final int initialCapacity, final int alignment) {
        return MemoryBufferImpl.expandableDirect(initialCapacity, alignment);
    }

    /**
     * Returns whether {@linkplain #mirrored(int, int) mirrored} buffers are supported: on Java 22 or later, through
     * FFM, on 64-bit Linux, macOS and Windows; also if native access is not enabled, as long as the JVM allows it with
     * a warning of its own.
     *
     * @return true if mirrored buffers are supported
     */
    public static boolean mirroringSupported() {
        return MemoryBufferImpl.mirroringSupported();
    }

    /**
     * Returns the granularity of the size of {@linkplain #mirrored(int, int) mirrored} buffers: the page size, 64 KB
     * on Windows.
     *
     * @return the granularity in bytes, a power of two
     * @throws UnsupportedOperationException if mirrored buffers are not {@linkplain #mirroringSupported() supported}
     */
    public static int mirrorGranularity() {
        return MemoryBufferImpl.mirrorGranularity();
    }

    /**
     * Maps a {@linkplain MemoryBinding#FIXED fixed} direct buffer of {@code copies * size} bytes whose memory of
     * {@code size} bytes is mapped {@code copies} times one after the other: index {@code i} and
     * {@code i + size} access the same byte, so that an access running over the end of a copy continues at the start
     * of the memory, for instance in a ring buffer whose entries never need to be split at its end, also known as a
     * magic, virtual memory or double-mapped ring buffer. Aligned to {@link #mirrorGranularity()}, with ordered access
     * and atomics. Copying between ranges of the buffer that are the same memory, overlapping modulo {@code size},
     * gives undefined data, as copies detect overlapping ranges by their addresses only.
     * <p>
     * The memory is unmapped by a cleaner thread once neither this buffer nor any buffer wrapping it or a range of
     * it is referenced any more, which the garbage collector decides; until then it takes {@code copies * size} bytes
     * of address space and {@code size} bytes of memory. Without native access enabled with
     * {@code --enable-native-access=ALL-UNNAMED}, the JVM warns once on the first call.
     * <p>
     * Allocates per call the buffer, the owner of its memory, its registration with the cleaner and a little for the
     * native calls; on the first call also the cleaner and its daemon thread. For buffers kept for long, not per
     * access.
     *
     * @param size the size of the memory in bytes, a positive multiple of {@link #mirrorGranularity()}
     * @param copies the number of times the memory is mapped, positive
     * @return the buffer, zeroed
     * @throws IllegalArgumentException      if the copies are not positive, the size is not a positive multiple of
     *                                       {@link #mirrorGranularity()}, or {@code copies * size} exceeds the
     *                                       maximum capacity of a buffer
     * @throws UnsupportedOperationException if mirrored buffers are not {@linkplain #mirroringSupported() supported},
     *                                       checked before the size
     * @throws java.io.UncheckedIOException  if mapping fails
     */
    public static MutableMemoryBuffer mirrored(final int size, final int copies) {
        return MemoryBufferImpl.mirrored(size, copies);
    }
}
