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
package org.tools4j.mmap.core.buffer.impl;

import org.tools4j.mmap.core.base.Describable;
import org.tools4j.mmap.core.config.CoreConfigurations;
import org.tools4j.mmap.core.unsafe.ContiguousMappings;

import java.lang.ref.Cleaner;
import java.util.concurrent.ThreadFactory;

/**
 * The owner of mirrored memory, held by every buffer wrapping it or a range of it: the memory is unmapped by a cleaner
 * once the owner is no longer referenced.
 */
final class MirroredMemory {
    /** The address of the memory, a multiple of {@link ContiguousMappings#granularity()} */
    final long address;

    private MirroredMemory(final long address) {
        this.address = address;
    }

    /**
     * Maps the given number of copies of anonymous memory one after the other, unmapped once the returned owner is no
     * longer referenced. Allocates the owner and its cleaner registration, and a little for the native calls.
     */
    static MirroredMemory map(final int size, final int copies) {
        final long address = ContiguousMappings.mapAnonymous(size, copies, ContiguousMappings.granularity());
        final Unmapping unmapping = new Unmapping(address, size, copies);
        try {
            final MirroredMemory memory = new MirroredMemory(address);
            Release.CLEANER.register(memory, unmapping);
            return memory;
        } catch (final RuntimeException | Error e) {
            unmapping.run();
            throw e;
        }
    }

    /** Unmaps the memory, referencing only its address, as the cleaner holds it until the owner is unreachable */
    private record Unmapping(long address, int size, int copies) implements Runnable, Describable {
        @Override
        public void run() {
            try {
                ContiguousMappings.unmap(address, size, copies);
            } catch (final RuntimeException e) {
                CoreConfigurations.defaultErrorListener().onError(this, "Failed to unmap mirrored memory", e);
            }
        }

        @Override
        public StringBuilder describeTo(final StringBuilder sb) {
            return sb.append("MirroredMemory:address=").append(address).append("|size=").append(size)
                    .append("|copies=").append(copies);
        }

        @Override
        public String toString() {
            return Describable.describe(this);
        }
    }

    /** The cleaner, with its own daemon thread, created on the first mirrored memory only */
    private static final class Release {
        static final ThreadFactory THREAD_FACTORY = runnable -> {
            final Thread thread = new Thread(runnable, "mmap-mirrored-memory-cleaner");
            thread.setDaemon(true);
            return thread;
        };
        static final Cleaner CLEANER = Cleaner.create(THREAD_FACTORY);
    }
}
