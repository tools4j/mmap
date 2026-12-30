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
package org.tools4j.mmap.core.internal;

/**
 * Whether {@link ContiguousMappings} can map segments contiguously: {@link #SUPPORTED}, or why not, so that the caller
 * may for instance warn and fall back to separate mappings.
 */
public enum ContiguousMappingSupport {
    /** Contiguous mappings are supported. */
    SUPPORTED("supported"),
    /** Contiguous mappings need Java 22 or later, and mmap-core built with it. */
    JDK_UNSUPPORTED("contiguous mappings need Java 22 or later, and mmap-core built with it"),
    /** Contiguous mappings need 64-bit Linux, macOS or Windows. */
    PLATFORM_UNSUPPORTED("contiguous mappings need 64-bit Linux, macOS or Windows"),
    /** Native access is not enabled with {@code --enable-native-access}, and mapping without it was not allowed. */
    NATIVE_ACCESS_DISABLED("contiguous mappings need native access, enable it with " +
            "--enable-native-access=ALL-UNNAMED"),
    /** Native access is denied by the JVM. */
    NATIVE_ACCESS_DENIED("contiguous mappings need native access, which the JVM denies");

    private final String description;

    ContiguousMappingSupport(final String description) {
        this.description = description;
    }

    /**
     * Returns a description of the support, for instance for a warning when falling back to separate mappings.
     *
     * @return the description, a constant string
     */
    public String description() {
        return description;
    }
}
