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

import org.tools4j.mmap.core.unsafe.UnsafeAccess;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.util.Objects;

/**
 * CRC-32 and CRC-32C checksums over a range of a {@link MemoryBuffer}, with the standard values of
 * {@link java.util.zip.CRC32} and {@link java.util.zip.CRC32C}.
 * <p>
 * The methods chain like zlib's {@code crc32()}: a checksum over consecutive ranges is computed by passing the result
 * for one range as the initial value of the next, starting with 0. For example, {@code crc32c(crc32c(b, 0, 4), b, 8, n)}
 * is the CRC-32C of bytes 0 to 3 followed by bytes 8 to {@code 8 + n - 1}, skipping bytes 4 to 7.
 * <p>
 * For direct memory, the methods call the JDK's internal implementations behind {@code CRC32} and {@code CRC32C}
 * directly through method handles, which the JIT compiler replaces with its intrinsics, using the CPU's CRC
 * instructions where available; they allocate nothing, unlike the JDK classes, which need an instance per checksum
 * and a {@code ByteBuffer} for memory other than a byte array. For heap memory, and for direct memory if the JDK's
 * internals are not accessible (e.g. with {@link MemoryAccessMode#FFM} without exporting
 * {@code java.base/jdk.internal.misc}), they compute the checksum in Java, one byte at a time, about 30 times slower.
 */
public enum Checksums {
    ;
    /** Reflected CRC-32 polynomial (IEEE 802.3) */
    private static final int CRC32_POLYNOMIAL = 0xEDB88320;
    /** Reflected CRC-32C polynomial (Castagnoli) */
    private static final int CRC32C_POLYNOMIAL = 0x82F63B78;

    /**
     * Returns the CRC-32 checksum of a range of the buffer.
     *
     * @param buffer the buffer
     * @param index the index of the first byte
     * @param length the number of bytes
     * @return the CRC-32 checksum, as {@link java.util.zip.CRC32#getValue()} returns it for the same bytes, cast to int
     * @throws IndexOutOfBoundsException if the range is not within the buffer
     */
    public static int crc32(final MemoryBuffer buffer, final int index, final int length) {
        return crc32(0, buffer, index, length);
    }

    /**
     * Returns the CRC-32 checksum of a range of the buffer, continuing the given checksum of the bytes before.
     *
     * @param crc the checksum of the bytes before, 0 for none
     * @param buffer the buffer
     * @param index the index of the first byte
     * @param length the number of bytes
     * @return the CRC-32 checksum of the bytes before followed by the range
     * @throws IndexOutOfBoundsException if the range is not within the buffer
     */
    public static int crc32(final int crc, final MemoryBuffer buffer, final int index, final int length) {
        Objects.checkFromIndexSize(index, length, buffer.capacity());
        if (buffer.isDirect() && Intrinsics.CRC32_ADDRESS != null) {
            try {
                return (int) Intrinsics.CRC32_ADDRESS.invokeExact(crc, buffer.address(), index, length);
            } catch (final Throwable e) {
                throw new IllegalStateException("CRC-32 failed", e);
            }
        }
        return ~software(Tables.CRC32, ~crc, buffer, index, length);
    }

    /**
     * Returns the CRC-32C checksum of a range of the buffer.
     *
     * @param buffer the buffer
     * @param index the index of the first byte
     * @param length the number of bytes
     * @return the CRC-32C checksum, as {@link java.util.zip.CRC32C#getValue()} returns it for the same bytes, cast to
     *         int
     * @throws IndexOutOfBoundsException if the range is not within the buffer
     */
    public static int crc32c(final MemoryBuffer buffer, final int index, final int length) {
        return crc32c(0, buffer, index, length);
    }

    /**
     * Returns the CRC-32C checksum of a range of the buffer, continuing the given checksum of the bytes before.
     *
     * @param crc the checksum of the bytes before, 0 for none
     * @param buffer the buffer
     * @param index the index of the first byte
     * @param length the number of bytes
     * @return the CRC-32C checksum of the bytes before followed by the range
     * @throws IndexOutOfBoundsException if the range is not within the buffer
     */
    public static int crc32c(final int crc, final MemoryBuffer buffer, final int index, final int length) {
        Objects.checkFromIndexSize(index, length, buffer.capacity());
        if (buffer.isDirect() && Intrinsics.CRC32C_ADDRESS != null) {
            try {
                //CRC32C keeps the register inverted and inverts it in getValue(), CRC32's native code does both
                return ~(int) Intrinsics.CRC32C_ADDRESS.invokeExact(~crc, buffer.address(), index, index + length);
            } catch (final Throwable e) {
                throw new IllegalStateException("CRC-32C failed", e);
            }
        }
        return ~software(Tables.CRC32C, ~crc, buffer, index, length);
    }

    /** Updates the inverted CRC register with the bytes of the range, one table lookup per byte */
    private static int software(final int[] table, final int register, final MemoryBuffer buffer, final int index,
                                final int length) {
        int r = register;
        final int end = index + length;
        for (int i = index; i < end; i++) {
            r = table[(r ^ buffer.getByte(i)) & 0xff] ^ (r >>> 8);
        }
        return r;
    }

    /**
     * The JDK's internal static methods the JIT compiler replaces with its CRC intrinsics, the same from Java 17 to
     * 27 at least; called with {@code invokeExact} through static final handles, which the JIT compiler inlines, so
     * that the intrinsic applies as if called directly. Initialised on the first checksum of direct memory; null if
     * the JDK's internals are not accessible.
     */
    private static final class Intrinsics {
        /** {@code CRC32.updateByteBuffer0(int crc, long address, int offset, int length)}, native */
        static final MethodHandle CRC32_ADDRESS;
        /** {@code CRC32C.updateDirectByteBuffer(int invertedCrc, long address, int offset, int end)} */
        static final MethodHandle CRC32C_ADDRESS;
        static {
            final MethodType type = MethodType.methodType(int.class, int.class, long.class, int.class, int.class);
            CRC32_ADDRESS = findStatic(java.util.zip.CRC32.class, "updateByteBuffer0", type);
            CRC32C_ADDRESS = findStatic(java.util.zip.CRC32C.class, "updateDirectByteBuffer", type);
        }

        /** Returns the handle, or null if the JDK's internals are not accessible */
        private static MethodHandle findStatic(final Class<?> owner, final String name, final MethodType type) {
            try {
                return UnsafeAccess.trustedLookup().findStatic(owner, name, type);
            } catch (final Throwable e) {
                //software fallback, e.g. FFM without access to jdk.internal.misc, or a JDK without the method
                return null;
            }
        }
    }

    /** Lookup tables of the software checksums of heap memory, initialised on the first checksum of heap memory */
    private static final class Tables {
        static final int[] CRC32 = table(CRC32_POLYNOMIAL);
        static final int[] CRC32C = table(CRC32C_POLYNOMIAL);

        private static int[] table(final int polynomial) {
            final int[] table = new int[256];
            for (int i = 0; i < table.length; i++) {
                int r = i;
                for (int bit = 0; bit < 8; bit++) {
                    r = (r & 1) != 0 ? (r >>> 1) ^ polynomial : r >>> 1;
                }
                table[i] = r;
            }
            return table;
        }
    }
}
