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
package org.tools4j.mmap.mapping.config;

import org.tools4j.mmap.core.internal.Pages;

/**
 * How mapping ahead pre-touches the pages of a region, faulting them in before the thread using the region gets
 * there: through {@code madvise}, populating the pages with one system call, writable ones with
 * {@code MADV_POPULATE_WRITE} and read-only ones with {@code MADV_POPULATE_READ}, or by touching each page, writing to
 * writable ones without changing them and reading read-only ones. {@code madvise} needs 64-bit Linux 5.14 or later,
 * Java 22 or later, and native access, enabled with {@code --enable-native-access=ALL-UNNAMED}; pages are touched
 * where it cannot be used. Selected by the system property {@value MappingConfigurations#PRE_TOUCH_PROPERTY}, see
 * {@link MappingConfigurations#defaultPreTouchMethod()}.
 * <p>
 * Pre-touching happens only on the thread mapping ahead, that is, with a mapping strategy that maps ahead
 * asynchronously. Warnings go to the error listener once per JVM. Whether pages are {@linkplain #populates()
 * populated} also decides what the touch-ahead mode {@link TouchAheadMode#AUTO} chooses in memory.
 */
public enum PreTouchMethod {
    /**
     * Populates through {@code madvise} if possible with native access enabled, and touches otherwise, warning only
     * if native access is not enabled on Java 22 or later; the default.
     */
    AUTO,
    /**
     * Populates through {@code madvise} whenever the JVM allows it, also if native access is not enabled, which the
     * JVM then warns about itself; touches with a warning otherwise: on Java 17 to 21, on other platforms, on Linux
     * before 5.14, and once the JVM denies native access.
     */
    MADVISE,
    /**
     * Always touches each page, also where {@code madvise} could be used, writing to writable pages without changing
     * them and reading read-only ones; a fault per page on the thread touching ahead instead of one system call per
     * range.
     */
    TOUCH;

    /**
     * Returns whether this method populates pages through {@code madvise} in this JVM, as far as known without
     * populating: false for {@link #TOUCH}, on Java 21 or earlier, on other platforms than Linux, and for {@link #AUTO}
     * without native access; true otherwise, also if the kernel turns out not to support it, before Linux 5.14.
     *
     * @return true if pages are populated
     */
    public boolean populates() {
        return this != TOUCH && Pages.populateAvailable(this == MADVISE);
    }
}
