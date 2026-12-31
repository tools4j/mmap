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
package org.tools4j.mmap.core.unsafe;

import org.tools4j.mmap.core.buffer.MemoryAccessMode;
import org.tools4j.mmap.core.config.CoreConfigurations;

/**
 * The memory access in use, chosen once per JVM by the system property
 * {@value CoreConfigurations#MEMORY_ACCESS_PROPERTY} when this class is initialised, i.e. when the first buffer is
 * created or memory is otherwise accessed first; for all buffers and anyone else accessing raw memory.
 */
@Unsafe
public enum SystemMemoryAccess {
    ;
    private static final int FFM_JAVA_VERSION = 22;
    private static final String FFM_MEMORY_ACCESS = "org.tools4j.mmap.core.unsafe.FfmMemoryAccess";
    private static final MemoryAccessMode MODE = CoreConfigurations.systemMemoryAccessMode();
    private static final MemoryAccess INSTANCE = MODE == MemoryAccessMode.FFM ? ffm() : UnsafeMemoryAccess.INSTANCE;

    /**
     * Returns the memory access in use.
     *
     * @return the memory access of the {@linkplain #mode() mode} in use
     * @throws IllegalArgumentException if the system property value is not the name of a memory access mode, on first
     *                                  use
     * @throws IllegalStateException if the mode is not available, such as FFM before Java 22, on first use
     */
    public static MemoryAccess instance() {
        return INSTANCE;
    }

    /**
     * Returns the memory access mode in use; it doesn't change when the system property changes later.
     *
     * @return the mode in use
     * @throws IllegalArgumentException if the system property value is not the name of a memory access mode, on first
     *                                  use
     * @throws IllegalStateException if the mode is not available, such as FFM before Java 22, on first use
     */
    public static MemoryAccessMode mode() {
        return MODE;
    }

    private static MemoryAccess ffm() {
        if (Runtime.version().feature() < FFM_JAVA_VERSION) {
            throw new IllegalStateException("Memory access through FFM needs Java " + FFM_JAVA_VERSION +
                    " or later, running on " + Runtime.version());
        }
        try {
            return (MemoryAccess) Class.forName(FFM_MEMORY_ACCESS).getEnumConstants()[0];
        } catch (final ClassNotFoundException e) {
            throw new IllegalStateException("Memory access through FFM is not in this build of mmap-core, " +
                    "built with Java " + (FFM_JAVA_VERSION - 1) + " or earlier", e);
        }
    }
}
