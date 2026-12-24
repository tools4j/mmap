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

import org.tools4j.mmap.mapping.api.FileInitialiser;

/**
 * Whether the pages of mapped files are to be backed by transparent huge pages of Linux, advised through
 * {@code madvise} for every mapping of a file, with {@code MADV_HUGEPAGE} or {@code MADV_NOHUGEPAGE}. Only mappings
 * starting at a multiple of the transparent huge page size and at least that long are advised, for instance regions
 * whose size is a multiple of it, typically 2 MB; files on {@code hugetlbfs} and {@code ramfs} never are. Advice needs
 * 64-bit Linux, Java 22 or later, and native access, enabled with {@code --enable-native-access=ALL-UNNAMED}. Selected
 * by the system property {@value MappingConfigurations#HUGE_PAGE_ADVICE_PROPERTY}, see
 * {@link MappingConfigurations#defaultHugePageAdvice()}.
 * <p>
 * On {@code tmpfs} mounted with {@code huge=advise}, files initialised by {@link FileInitialiser#ZERO} get their new
 * space allocated in huge pages when advised to use them, through a temporary mapping populated after the advice,
 * instead of {@code fallocate}, which allocates small pages there; a full {@code tmpfs} still fails when the space is
 * allocated. Other initialisers write through the file, which allocates small pages.
 * <p>
 * On disk, huge pages make each {@code msync} write back whole huge pages, 2 MB for a few bytes changed, so
 * {@link #HUGEPAGE} is not recommended for files synced often, such as queues with sync mode {@code ON}.
 * <p>
 * Warnings go to the error listener once per JVM.
 */
public enum HugePageAdvice {
    /**
     * Advises {@link #HUGEPAGE} on {@code tmpfs} backing only advised mappings with huge pages, mounted with
     * {@code huge=advise}, and nothing elsewhere, including {@code tmpfs} mounted {@code huge=always}, which uses huge
     * pages anyway; warns only if native access is not enabled on Java 22 or later; the default.
     */
    AUTO,
    /** Gives no advice, never warning; the kernel decides by its settings. */
    OFF,
    /**
     * Advises {@code MADV_HUGEPAGE}, also on disk, and also if native access is not enabled, which the JVM then warns
     * about itself; warns if advice is not possible: on Java 17 to 21, on other platforms, on kernels without
     * transparent huge pages, and once the JVM denies native access.
     */
    HUGEPAGE,
    /**
     * Advises {@code MADV_NOHUGEPAGE}, for instance on {@code tmpfs} mounted with {@code huge=always}, warning like
     * {@link #HUGEPAGE}.
     */
    NOHUGEPAGE
}
