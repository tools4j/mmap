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
package org.tools4j.mmap.queue.impl;

import org.tools4j.mmap.core.buffer.MemoryBuffer;
import org.tools4j.mmap.core.buffer.MemoryBufferFlyweight;
import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.queue.api.Entry;

/**
 * The {@link Entry} of entry readers and iterators: the {@linkplain EntryHeaderFlyweight entry header} plus a buffer
 * wrapping the entry data after it.
 */
final class EntryFlyweight extends EntryHeaderFlyweight implements Entry {
    private final MemoryBufferFlyweight payload = MemoryBuffers.flyweight();

    @Override
    void wrap(final MemoryBuffer buffer, final long index, final boolean checksums) {
        super.wrap(buffer, index, checksums);
        payload.wrap(buffer, OFFSET_PAYLOAD, length());
    }

    @Override
    void unwrap() {
        super.unwrap();
        payload.unwrap();
    }

    @Override
    public MemoryBuffer buffer() {
        return payload;
    }

    @Override
    public String toString() {
        return toString("EntryFlyweight:");
    }
}
