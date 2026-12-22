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
package org.tools4j.mmap.core.buffer.impl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.tools4j.mmap.core.buffer.MemoryBinding;
import org.tools4j.mmap.core.buffer.MemoryBuffer;
import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;

import java.nio.ReadOnlyBufferException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.mock;

/**
 * Unit test for the slices, read-only views and copies of {@link MemoryBuffers}, implemented by
 * {@link MemoryBufferImpl}.
 */
class MemoryBuffersTest {

    private static final int CAPACITY = 64;
    private static final int INDEX = 8;
    private static final int LENGTH = 16;

    private static MutableMemoryBuffer filled(final TestMemory memory) {
        final MutableMemoryBuffer buffer = memory.create(CAPACITY);
        for (int i = 0; i < CAPACITY; i++) {
            buffer.putByte(i, (byte) i);
        }
        return buffer;
    }

    @ParameterizedTest(name = "memory={0}")
    @EnumSource(TestMemory.class)
    void sliceSharesRangeOfMemory(final TestMemory memory) {
        final MutableMemoryBuffer source = filled(memory);
        final MutableMemoryBuffer slice = MemoryBuffers.slice(source, INDEX, LENGTH);

        assertEquals(LENGTH, slice.capacity());
        assertEquals(MemoryBinding.FIXED, slice.binding());
        assertFalse(slice.isReadOnly());
        assertEquals(source.getLong(INDEX), slice.getLong(0));
        assertThrows(IndexOutOfBoundsException.class, () -> slice.getByte(LENGTH));

        slice.putLong(8, 42);
        assertEquals(42, source.getLong(INDEX + 8), "written through the slice");
        source.putLong(INDEX, 7);
        assertEquals(7, slice.getLong(0), "written through the source");
        if (memory.orderedAccess) {
            assertTrue(slice.compareAndSetLong(0, 7, 8));
            assertEquals(8, source.getLongVolatile(INDEX));
        } else {
            assertThrows(UnsupportedOperationException.class, () -> slice.getLongAcquire(0));
        }
    }

    @Test
    void sliceOfRangeNotWithinBufferIsRejected() {
        final MutableMemoryBuffer source = MemoryBuffers.allocateHeap(CAPACITY);
        assertThrows(IndexOutOfBoundsException.class, () -> MemoryBuffers.slice(source, CAPACITY - 8, 16));
        assertThrows(IndexOutOfBoundsException.class, () -> MemoryBuffers.slice(source, -1, 8));
        assertThrows(IndexOutOfBoundsException.class, () -> MemoryBuffers.readOnly(source, 0, CAPACITY + 1));
        assertThrows(IndexOutOfBoundsException.class, () -> MemoryBuffers.copyOf(source, 1, CAPACITY));
    }

    @ParameterizedTest(name = "memory={0}")
    @EnumSource(TestMemory.class)
    void readOnlyViewSeesWritesOfSourceAndRejectsWrites(final TestMemory memory) {
        final MutableMemoryBuffer source = filled(memory);
        final MemoryBuffer view = MemoryBuffers.readOnly(source, INDEX, LENGTH);
        //safe: the point of the test is that a cast gives no write access
        final MutableMemoryBuffer cast = (MutableMemoryBuffer) view;

        assertEquals(LENGTH, view.capacity());
        assertTrue(view.isReadOnly());
        assertEquals(source.getInt(INDEX + 4), view.getInt(4));
        source.putInt(INDEX + 4, 99);
        assertEquals(99, view.getInt(4), "a view, not a copy");
        assertThrows(ReadOnlyBufferException.class, () -> cast.putInt(4, 1));
        if (memory.orderedAccess) {
            assertEquals(99, view.getIntAcquire(4));
            assertThrows(ReadOnlyBufferException.class, () -> cast.putIntRelease(4, 1));
            assertThrows(ReadOnlyBufferException.class, () -> cast.compareAndSetInt(4, 99, 1));
        }
        assertEquals(99, source.getInt(INDEX + 4), "unchanged");
        assertEquals(CAPACITY, MemoryBuffers.readOnly(source).capacity());
    }

    @Test
    void sliceOfReadOnlyBufferIsReadOnly() {
        final MemoryBuffer view = MemoryBuffers.readOnly(MemoryBuffers.allocateHeap(CAPACITY));
        final MemoryBuffer slice = MemoryBuffers.slice(view, INDEX, LENGTH);
        assertTrue(slice.isReadOnly());
        //safe: the point of the test is that a cast gives no write access
        assertThrows(ReadOnlyBufferException.class, () -> ((MutableMemoryBuffer) slice).putLong(0, 1));
        assertThrows(ReadOnlyBufferException.class, () -> ((MutableMemoryBuffer) slice).putLongRelease(0, 1));
    }

    @ParameterizedTest(name = "memory={0}")
    @EnumSource(TestMemory.class)
    void copyOfIsIndependentWritableBufferOfSameKindWithOrderedAccess(final TestMemory memory) {
        final MutableMemoryBuffer source = filled(memory);
        final MutableMemoryBuffer copy = MemoryBuffers.copyOf(MemoryBuffers.readOnly(source), INDEX, LENGTH);

        assertEquals(LENGTH, copy.capacity());
        assertEquals(MemoryBinding.FIXED, copy.binding());
        assertFalse(copy.isReadOnly(), "writable, also as a copy of a read-only buffer");
        assertEquals(source.isDirect(), copy.isDirect(), "same kind of memory");
        for (int i = 0; i < LENGTH; i++) {
            assertEquals((byte) (INDEX + i), copy.getByte(i));
        }
        source.putLong(INDEX, 5);
        assertEquals(source.getLong(INDEX + 8), copy.getLong(8));
        assertNotEquals(5, copy.getLong(0), "a copy, not a view");
        assertTrue(copy.compareAndSetLong(0, copy.getLong(0), 6), "ordered access, whatever the source");
        assertEquals(5, source.getLong(INDEX), "source unchanged");
        assertEquals(CAPACITY, MemoryBuffers.copyOf(source).capacity());
    }

    @Test
    void sliceKeepsOldMemoryOfExpandableBufferThatGrows() {
        final MutableMemoryBuffer source = MemoryBuffers.expandableDirect(16);
        source.putLong(0, 1);
        final MutableMemoryBuffer slice = MemoryBuffers.slice(source, 0, 8);
        source.putLong(1024, 2);
        source.putLong(0, 3);
        assertEquals(1, slice.getLong(0), "old memory, still valid");
    }

    @Test
    void otherImplementationIsCopiedButNotShared() {
        final MutableMemoryBuffer real = filled(TestMemory.HEAP);
        final MemoryBuffer other = mock(MemoryBuffer.class, delegatesTo(real));
        assertThrows(IllegalArgumentException.class, () -> MemoryBuffers.slice(other, 0, 8));
        assertThrows(IllegalArgumentException.class, () -> MemoryBuffers.readOnly(other));
        final MutableMemoryBuffer copy = MemoryBuffers.copyOf(other, INDEX, LENGTH);
        assertEquals(real.getLong(INDEX), copy.getLong(0));
        assertFalse(copy.isDirect());
        final MutableMemoryBuffer realDirect = filled(TestMemory.DIRECT);
        final MemoryBuffer otherDirect = mock(MemoryBuffer.class, delegatesTo(realDirect));
        final MutableMemoryBuffer directCopy = MemoryBuffers.copyOf(otherDirect);
        assertTrue(directCopy.isDirect(), "direct, as the other buffer says");
        assertEquals(realDirect.getLong(INDEX), directCopy.getLong(INDEX));
    }
}
