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

import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;
import org.tools4j.mmap.core.unsafe.Unsafe;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.MutableMapping;

import java.util.Objects;

import static org.tools4j.mmap.mapping.api.NullValues.NULL_ADDRESS;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_POSITION;

public enum NullMapping implements MutableMapping {
    INSTANCE;

    @Override
    public AccessMode accessMode() {
        return AccessMode.READ_ONLY;
    }

    @Override
    public long position() {
        return NULL_POSITION;
    }

    @Override
    public long limit() {
        return NULL_POSITION;
    }

    @Override
    @Unsafe
    public long address() {
        return NULL_ADDRESS;
    }

    @Override
    public int bytesAvailable() {
        return 0;
    }

    @Override
    public MutableMemoryBuffer buffer() {
        return MemoryBuffers.EMPTY;
    }

    @Override
    public boolean isMapped() {
        return false;
    }

    @Override
    public boolean isClosed() {
        return false;
    }

    @Override
    public void sync() {
        //nothing mapped
    }

    @Override
    public void sync(final long position) {
        //nothing mapped
    }

    @Override
    public void sync(final long position, final long length) {
        Objects.checkFromIndexSize(0, length, 0);
    }

    @Override
    public void close() {
        //not closeable
    }

    @Override
    public String toString() {
        return "NullMapping";
    }
}
