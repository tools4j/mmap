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
 * Cache line constants for padding values written by different threads onto different cache lines.
 */
public enum CacheLines {
    ;

    /**
     * Cache line length in bytes assumed for padding, pinned rather than detected so that layouts are the same on all
     * platforms; 64 bytes on x86 and most ARM processors.
     */
    public static final int CACHE_LINE_LENGTH = 64;

    /**
     * Padding in bytes on each side of a value written by one thread and read by another in a hot loop: two cache
     * lines, as Intel's adjacent-line prefetcher fetches lines in 128-byte pairs, and some ARM processors, Apple's for
     * instance, have 128-byte lines.
     */
    public static final int PADDING_LENGTH = 2 * CACHE_LINE_LENGTH;
}
