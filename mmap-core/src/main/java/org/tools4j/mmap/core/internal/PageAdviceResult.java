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
 * The result of advice on mapped pages through {@code madvise}, see {@link Pages}: {@link #ADVISED}, {@link #FAILED},
 * or why {@code madvise} could not be used, so that the caller may for instance touch the pages instead.
 */
public enum PageAdviceResult {
    /** The advice was given: for populating, the pages were faulted in, writable if requested. */
    ADVISED("advised", false),
    /** Advice needs Java 22 or later, and mmap-core built with it. */
    JDK_UNSUPPORTED("madvise needs Java 22 or later, and mmap-core built with it", true),
    /** Advice needs 64-bit Linux. */
    PLATFORM_UNSUPPORTED("madvise needs 64-bit Linux", true),
    /** Native access is not enabled with {@code --enable-native-access}, and advice without it was not allowed. */
    NATIVE_ACCESS_DISABLED("madvise needs native access, enable it with --enable-native-access=ALL-UNNAMED", true),
    /** Native access is denied by the JVM. */
    NATIVE_ACCESS_DENIED("madvise needs native access, which the JVM denies", true),
    /**
     * The kernel does not support the advice: populating needs Linux 5.14 or later, huge page advice a kernel with
     * transparent huge pages; remembered for the JVM.
     */
    KERNEL_UNSUPPORTED("the kernel does not support the advice: MADV_POPULATE_READ and MADV_POPULATE_WRITE need " +
            "Linux 5.14 or later, MADV_HUGEPAGE and MADV_NOHUGEPAGE transparent huge pages", true),
    /**
     * The advice failed, for instance populating a range beyond the end of the file, which touching would not survive
     * either: the caller must not touch the pages, a real access gets the error.
     */
    FAILED("madvise failed", false);

    private final String description;
    private final boolean unsupported;

    PageAdviceResult(final String description, final boolean unsupported) {
        this.description = description;
        this.unsupported = unsupported;
    }

    /**
     * Returns a description of the result, for instance for a warning when touching the pages instead.
     *
     * @return the description, a constant string
     */
    public String description() {
        return description;
    }

    /**
     * Returns whether {@code madvise} could not be used, so that the caller may touch the pages instead.
     *
     * @return true if unsupported, false if advised or failed
     */
    public boolean unsupported() {
        return unsupported;
    }
}
