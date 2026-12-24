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
package org.tools4j.mmap.mapping.unsafe;

import org.tools4j.mmap.core.base.Describable;
import org.tools4j.mmap.core.base.ErrorListener;
import org.tools4j.mmap.core.internal.FileStores;
import org.tools4j.mmap.core.internal.OS;
import org.tools4j.mmap.core.internal.PageAdviceResult;
import org.tools4j.mmap.core.internal.Pages;
import org.tools4j.mmap.core.internal.TransparentHugePages;
import org.tools4j.mmap.core.unsafe.Unsafe;
import org.tools4j.mmap.mapping.config.HugePageAdvice;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.mapping.config.MappingConfigurations.HUGE_PAGE_ADVICE_PROPERTY;

/**
 * Advises the mappings of a file to be backed by transparent huge pages or not, as the {@link HugePageAdvice}
 * resolved for the file when it is opened asks for, warning as it asks for; thread safe.
 */
@Unsafe
final class HugePageAdvisor {
    private static final String TMPFS = "tmpfs";
    /** The advice results reported once per JVM, as bits by ordinal */
    private static final AtomicInteger REPORTED_RESULTS = new AtomicInteger();
    /** The advisor of files whose mappings get no advice */
    static final HugePageAdvisor NONE = new HugePageAdvisor();

    private final Describable owner;
    private final File file;
    private final HugePageAdvice advice;
    private final boolean explicit;
    private final boolean adviceOnlyTmpfs;
    private final long hugePageSize;
    private final ErrorListener errorListener;

    private HugePageAdvisor() {
        this.owner = null;
        this.file = null;
        this.advice = HugePageAdvice.OFF;
        this.explicit = false;
        this.adviceOnlyTmpfs = false;
        this.hugePageSize = 0;
        this.errorListener = ErrorListener.NO_OP;
    }

    private HugePageAdvisor(final Describable owner,
                            final File file,
                            final HugePageAdvice advice,
                            final boolean explicit,
                            final boolean adviceOnlyTmpfs,
                            final long hugePageSize,
                            final ErrorListener errorListener) {
        this.owner = requireNonNull(owner);
        this.file = requireNonNull(file);
        this.advice = requireNonNull(advice);
        this.explicit = explicit;
        this.adviceOnlyTmpfs = adviceOnlyTmpfs;
        this.hugePageSize = hugePageSize;
        this.errorListener = requireNonNull(errorListener);
    }

    /**
     * Returns the advisor for the given file, resolving the configured advice by the file system of the file:
     * nothing on {@code hugetlbfs} and {@code ramfs}, and for {@link HugePageAdvice#AUTO}, {@code HUGEPAGE} on
     * {@code tmpfs} backing only advised mappings with huge pages, nothing elsewhere.
     *
     * @param owner         the file mapper owning the file, the source of warnings
     * @param file          the file, or a file not created yet in an existing directory
     * @param advice        the configured advice
     * @param errorListener the listener warned when advice is not possible
     * @return the advisor of the file, {@link #NONE} if its mappings get no advice
     * @throws UncheckedIOException if the file system of the file cannot be determined
     */
    static HugePageAdvisor forFile(final Describable owner,
                                   final File file,
                                   final HugePageAdvice advice,
                                   final ErrorListener errorListener) {
        final boolean explicit = advice == HugePageAdvice.HUGEPAGE || advice == HugePageAdvice.NOHUGEPAGE;
        if (advice == HugePageAdvice.OFF || (!explicit && !OS.LINUX)) {
            return NONE;
        }
        try {
            final String type = FileStores.type(existing(file));
            if (type.equals(FileStores.HUGETLBFS) || type.equals("ramfs")) {
                return NONE;
            }
            final boolean adviceOnlyTmpfs = type.equals(TMPFS) && TransparentHugePages.adviceOnly(file);
            if (!explicit && !adviceOnlyTmpfs) {
                return NONE;
            }
            return new HugePageAdvisor(owner, file, explicit ? advice : HugePageAdvice.HUGEPAGE, explicit,
                    adviceOnlyTmpfs,
                    TransparentHugePages.size(), errorListener);
        } catch (final IOException e) {
            throw new UncheckedIOException("Failed to determine the huge page advice for file " + file, e);
        }
    }

    private static File existing(final File file) {
        final File absolute = file.getAbsoluteFile();
        return absolute.exists() ? absolute : absolute.getParentFile();
    }

    /**
     * Returns true if the file's pages are advised to be huge, on tmpfs backing only advised mappings with huge pages,
     * where fallocate allocates small pages
     */
    boolean hugeOnAdviceOnlyTmpfs() {
        return adviceOnlyTmpfs && advice == HugePageAdvice.HUGEPAGE;
    }

    /** Returns the size of transparent huge pages, 0 if unknown */
    long hugePageSize() {
        return hugePageSize;
    }

    /** Returns true to advise also without native access enabled, for an explicitly configured advice */
    boolean withoutNativeAccess() {
        return explicit;
    }

    /**
     * Advises the given mapping if it starts at a multiple of the huge page size and is at least that long, and
     * returns the length to pre-touch: rounded down to whole huge pages if advised huge, so that the tail is
     * populated by the mapping of the next region, as one mapping can map a huge page only if it covers it whole.
     *
     * @param position the file position of the mapping
     * @param address  the address of the mapping
     * @param length   the length of the mapping
     * @return the length to pre-touch, positive
     */
    int advise(final long position, final long address, final int length) {
        if (advice == HugePageAdvice.OFF ||
                (hugePageSize > 0 && (position % hugePageSize != 0 || length < hugePageSize))) {
            return length;
        }
        final boolean huge = advice == HugePageAdvice.HUGEPAGE;
        final PageAdviceResult result = Pages.adviseHugePages(address, length, huge, explicit);
        if (result != PageAdviceResult.ADVISED) {
            warn(result);
            return length;
        }
        return huge && hugePageSize > 0 ? (int) (length - length % hugePageSize) : length;
    }

    /** Warns once per JVM per result, AUTO only if native access is not enabled or advice failed */
    void warn(final PageAdviceResult result) {
        if (warns(explicit, result) && firstReport(result)) {
            errorListener.onWarning(owner, "Huge page advice " + advice + " is not given, as " +
                    result.description() + ", for file " + file + " and others; set " + HUGE_PAGE_ADVICE_PROPERTY +
                    "=OFF to give none without warning");
        }
    }

    static boolean warns(final boolean explicit, final PageAdviceResult result) {
        return switch (result) {
            case ADVISED -> false;
            case NATIVE_ACCESS_DISABLED, FAILED -> true;
            case JDK_UNSUPPORTED, PLATFORM_UNSUPPORTED, NATIVE_ACCESS_DENIED, KERNEL_UNSUPPORTED -> explicit;
        };
    }

    /** Returns true the first time per JVM for the given result */
    private static boolean firstReport(final PageAdviceResult result) {
        final int bit = 1 << result.ordinal();
        int reported;
        do {
            reported = REPORTED_RESULTS.get();
            if ((reported & bit) != 0) {
                return false;
            }
        } while (!REPORTED_RESULTS.compareAndSet(reported, reported | bit));
        return true;
    }

    @Override
    public String toString() {
        return "HugePageAdvisor:file=" + file + "|advice=" + advice + "|hugePageSize=" + hugePageSize;
    }
}
