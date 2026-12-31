/*
 * The MIT License (MIT)
 *
 * Copyright (c) 2016-2027 tools4j.org (Marco Terzer, Anton Anufriev)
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
package org.tools4j.mmap.mapping.impl;

import org.tools4j.mmap.core.buffer.MemoryBufferFlyweight;
import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;
import org.tools4j.mmap.core.internal.Closeables;
import org.tools4j.mmap.core.unsafe.Unsafe;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.FixedMutableMapping;
import org.tools4j.mmap.mapping.unsafe.FileMapper;
import org.tools4j.mmap.mapping.unsafe.FixedSizeFileMapper;
import org.tools4j.mmap.mapping.unsafe.MappingMode;

import java.util.Objects;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.core.internal.Validations.validateNonNegative;
import static org.tools4j.mmap.core.internal.Validations.validateNotClosed;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_ADDRESS;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_POSITION;
import static org.tools4j.mmap.mapping.impl.Constants.REGION_SIZE_GRANULARITY;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateFixedMappingLength;

public final class FixedMappingImpl implements FixedMutableMapping {
    private final FileMapper fileMapper;
    private final boolean closeFileMapperOnClose;
    private final int fileSize;
    /** File mappings must start at a granularity aligned position, the buffer starts pageOffset bytes later */
    private final int pageOffset;
    private final MemoryBufferFlyweight buffer = MemoryBuffers.flyweight();
    private long mappedPosition;

    @Unsafe
    public FixedMappingImpl(final FixedSizeFileMapper fileMapper) {
        this(fileMapper, 0L);
    }

    @Unsafe
    public FixedMappingImpl(final FixedSizeFileMapper fileMapper, final long offset) {
        this(fileMapper, offset, mappingLength(fileMapper, offset), true);
    }

    @Unsafe
    public FixedMappingImpl(final FileMapper fileMapper, final long offset, final int length) {
        this(fileMapper, offset, length, true);
    }

    @Unsafe
    public FixedMappingImpl(final FileMapper fileMapper,
                            final long offset,
                            final int length,
                            final boolean closeFileMapperOnClose) {
        requireNonNull(fileMapper);
        try {
            validateNonNegative("offset", offset);
            validateNonNegative("length", length);
            this.fileMapper = fileMapper;
            this.closeFileMapperOnClose = closeFileMapperOnClose;
            this.fileSize = length;
            this.pageOffset = (int) (offset & (REGION_SIZE_GRANULARITY - 1));
            if (length > Integer.MAX_VALUE - pageOffset) {
                throw new IllegalArgumentException("Mapping length " + length + " exceeds integer limit when aligned " +
                        "to granularity " + REGION_SIZE_GRANULARITY + " for offset " + offset);
            }
            final long pageAddress = map(fileMapper, offset - pageOffset, length + pageOffset);
            buffer.wrap(pageAddress + pageOffset, length);
            if (fileMapper.accessMode() == AccessMode.READ_ONLY) {
                buffer.makeReadOnly();
            }
            this.mappedPosition = offset;
        } catch (final Throwable t) {
            if (closeFileMapperOnClose) {
                Closeables.closeOnFailure(fileMapper, t);
            }
            throw t;
        }
    }

    /** Returns the length from offset to the end of the file, closing the file mapper if the offset is invalid */
    private static int mappingLength(final FixedSizeFileMapper fileMapper, final long offset) {
        try {
            final long fileSize = fileMapper.fileSize();
            validateFixedMappingLength(offset, fileSize);
            return (int) (fileSize - offset);
        } catch (final Throwable t) {
            Closeables.closeOnFailure(fileMapper, t);
            throw t;
        }
    }

    private static long map(final FileMapper fileMapper, final long position, final int length) {
        //NOTE: no pre-touch, the mapping is used by the thread creating it
        final long address = fileMapper.map(position, length, MappingMode.MAP_OR_CREATE);
        if (address != NULL_ADDRESS) {
            return address;
        }
        throw new IllegalArgumentException("Fixed-size mapping failed: fileMapper=" + fileMapper +
                ", length=" + length);
    }

    private static void unmap(final FileMapper fileMapper,
                              final long position,
                              final long address,
                              final int length) {
        if (address != NULL_ADDRESS) {
            assert position != NULL_POSITION;
            fileMapper.unmap(position, address, length);
        } else {
            assert position == NULL_POSITION;
        }
    }

    @Override
    public AccessMode accessMode() {
        return fileMapper.accessMode();
    }

    @Override
    public long position() {
        return mappedPosition;
    }

    @Override
    @Unsafe
    public long address() {
        return buffer.address();
    }

    @Override
    public boolean isMapped() {
        return mappedPosition != NULL_POSITION;
    }

    @Override
    public boolean isClosed() {
        return mappedPosition == NULL_POSITION;
    }

    @Override
    public MutableMemoryBuffer buffer() {
        return buffer;
    }

    @Override
    public void sync() {
        validateNotClosed(this);
        syncFromOffset(0, buffer.capacity());
    }

    @Override
    public void sync(final long position) {
        validateNotClosed(this);
        final long offset = position - mappedPosition;
        Objects.checkFromIndexSize(offset, 0, buffer.capacity());
        syncFromOffset((int) offset, buffer.capacity() - (int) offset);
    }

    @Override
    public void sync(final long position, final long length) {
        validateNotClosed(this);
        final long offset = position - mappedPosition;
        Objects.checkFromIndexSize(offset, length, buffer.capacity());
        syncFromOffset((int) offset, (int) length);
    }

    private void syncFromOffset(final int offset, final int length) {
        if (length > 0 && fileMapper.accessMode() != AccessMode.READ_ONLY) {
            fileMapper.sync(mappedPosition - pageOffset, address() - pageOffset, pageOffset + offset, length);
        }
    }

    @Override
    public void close() {
        final long position = mappedPosition;
        if (position != NULL_POSITION) {
            mappedPosition = NULL_POSITION;
            final long address = address();
            buffer.unwrap();
            unmap(fileMapper, position - pageOffset, address - pageOffset, fileSize + pageOffset);
            if (closeFileMapperOnClose) {
                fileMapper.close();
            }
        }
    }

    @Override
    public String toString() {
        return "FixedMappingImpl" +
                ":position=" + mappedPosition +
                "|size=" + fileSize +
                "|accessMode=" + accessMode() +
                "|closed=" + isClosed();
    }
}
