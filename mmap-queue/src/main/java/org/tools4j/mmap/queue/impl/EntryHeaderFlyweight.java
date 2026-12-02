package org.tools4j.mmap.queue.impl;

import org.tools4j.mmap.core.buffer.MemoryBuffer;
import org.tools4j.mmap.core.buffer.MemoryBufferFlyweight;
import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.mapping.api.DynamicMapping;
import org.tools4j.mmap.queue.api.Entry;

final class EntryFlyweight implements Entry {
    static final int OFFSET_LENGTH      = 0;
    static final int OFFSET_CHECKSUM    = Integer.BYTES;
    static final int OFFSET_PAYLOAD     = OFFSET_CHECKSUM + Integer.BYTES;

    private MemoryBuffer buffer;
    private int index;
    private final MemoryBufferFlyweight payload = MemoryBuffers.flyweight();

    void wrapHeader(final DynamicMapping mapping, final int index) {
        this.buffer = mapping.buffer();
        this.index = index;
    }

    void wrap(final DynamicMapping mapping, final int index, final int length) {
        wrapHeader(mapping, index);
        payload.wrap(mapping.buffer(), OFFSET_PAYLOAD, length - OFFSET_PAYLOAD);
    }

    private void unwrap() {

        if (payload.capacity() > 0) {
            payload.unwrap();
        }
    }

    @Override
    public long index() {
        return index;
    }

    @Override
    public int storedChecksum() {
        return 0;
    }
}
