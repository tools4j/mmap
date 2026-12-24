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

import java.lang.reflect.InvocationTargetException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Advice on mapped pages through {@code madvise}, on 64-bit Linux with Java 22 or later, through FFM: populating them,
 * so that they are faulted in by one system call instead of a fault per page, on Linux 5.14 or later, and whether to
 * back them with transparent huge pages.
 */
public enum Pages {
    ;

    //advice values of Linux, the same on x86_64 and aarch64
    static final int MADV_HUGEPAGE = 14;
    static final int MADV_NOHUGEPAGE = 15;
    static final int MADV_POPULATE_READ = 22;
    static final int MADV_POPULATE_WRITE = 23;
    private static final int EINVAL = 22;
    /** The advices the kernel was found not to support, as bits by advice, remembered for the JVM */
    private static final AtomicInteger KERNEL_UNSUPPORTED = new AtomicInteger();

    /**
     * Populates the pages of the given range of a file mapping with {@code MADV_POPULATE_WRITE}, faulting them in
     * writable, or with {@code MADV_POPULATE_READ}, faulting them in for reading, without changing them; for instance
     * on a thread mapping ahead, so that the thread using the mapping takes no page faults. Allocates nothing if
     * successful.
     *
     * @param address             the start of the range, as returned by mapping the file
     * @param length              the length of the range, positive
     * @param writable            true to populate writable, for a writable mapping, false for reading
     * @param withoutNativeAccess true to populate also if native access is not enabled, as long as the JVM allows it
     *                            with a warning of its own, false to populate only if native access is enabled
     * @return {@link PageAdviceResult#ADVISED}, {@link PageAdviceResult#FAILED}, or why {@code madvise} could not be
     *         used
     */
    public static PageAdviceResult populate(final long address, final long length, final boolean writable,
                                            final boolean withoutNativeAccess) {
        return advise(address, length, writable ? MADV_POPULATE_WRITE : MADV_POPULATE_READ, withoutNativeAccess);
    }

    /**
     * Advises the kernel to back the pages of the given range of a mapping with transparent huge pages, with
     * {@code MADV_HUGEPAGE}, or not to, with {@code MADV_NOHUGEPAGE}; pages faulted in afterwards follow the advice.
     * Allocates nothing if successful.
     *
     * @param address             the start of the range, as returned by mapping the file
     * @param length              the length of the range, positive
     * @param huge                true for {@code MADV_HUGEPAGE}, false for {@code MADV_NOHUGEPAGE}
     * @param withoutNativeAccess true to advise also if native access is not enabled, as long as the JVM allows it
     *                            with a warning of its own, false to advise only if native access is enabled
     * @return {@link PageAdviceResult#ADVISED}, {@link PageAdviceResult#FAILED}, or why {@code madvise} could not be
     *         used
     */
    public static PageAdviceResult adviseHugePages(final long address, final long length, final boolean huge,
                                                   final boolean withoutNativeAccess) {
        return advise(address, length, huge ? MADV_HUGEPAGE : MADV_NOHUGEPAGE, withoutNativeAccess);
    }

    private static PageAdviceResult advise(final long address, final long length, final int advice,
                                           final boolean withoutNativeAccess) {
        final PageAdviceResult unsupported = Support.UNSUPPORTED;
        if (unsupported != null) {
            return unsupported;
        }
        if (!withoutNativeAccess && !Support.NATIVE_ACCESS_ENABLED) {
            return PageAdviceResult.NATIVE_ACCESS_DISABLED;
        }
        final int adviceBit = 1 << advice;
        if ((KERNEL_UNSUPPORTED.get() & adviceBit) != 0) {
            return PageAdviceResult.KERNEL_UNSUPPORTED;
        }
        final PageAdvisor advisor = Advisor.ADVISOR;
        if (advisor == null) {
            return Advisor.FAILURE;
        }
        final int errno = advisor.advise(address, length, advice);
        if (errno == 0) {
            return PageAdviceResult.ADVISED;
        }
        if (errno == EINVAL) {
            KERNEL_UNSUPPORTED.getAndUpdate(bits -> bits | adviceBit);
            return PageAdviceResult.KERNEL_UNSUPPORTED;
        }
        return PageAdviceResult.FAILED;
    }

    /** Whether advice through FFM is possible at all, initialised on first use */
    private static final class Support {
        /** Why advice is not possible, whatever the mode, or null if it may be */
        static final PageAdviceResult UNSUPPORTED = !NativeSupport.FFM_JDK ? PageAdviceResult.JDK_UNSUPPORTED
                : OS.LINUX ? null : PageAdviceResult.PLATFORM_UNSUPPORTED;
        static final boolean NATIVE_ACCESS_ENABLED = UNSUPPORTED == null && NativeSupport.nativeAccessEnabled();
    }

    /**
     * The native advisor, initialised when first needed only, as creating it is a restricted operation for which the
     * JVM warns unless native access is enabled
     */
    private static final class Advisor {
        static final String FFM_PAGE_ADVISOR = "org.tools4j.mmap.core.internal.FfmPageAdvisor";
        /** The advisor, or null if it cannot be created */
        static final PageAdvisor ADVISOR;
        /** Why the advisor cannot be created, or null if it was */
        static final PageAdviceResult FAILURE;
        static {
            PageAdvisor advisor = null;
            PageAdviceResult failure = null;
            try {
                advisor = Class.forName(FFM_PAGE_ADVISOR).asSubclass(PageAdvisor.class)
                        .getDeclaredConstructor().newInstance();
            } catch (final ClassNotFoundException e) {
                failure = PageAdviceResult.JDK_UNSUPPORTED;//mmap-core built with Java 21 or earlier
            } catch (final InvocationTargetException e) {
                if (e.getCause() instanceof IllegalCallerException) {
                    failure = PageAdviceResult.NATIVE_ACCESS_DENIED;
                } else if (e.getCause() instanceof UnsupportedOperationException) {
                    failure = PageAdviceResult.PLATFORM_UNSUPPORTED;//not 64-bit, or madvise not found
                } else {
                    throw new IllegalStateException("Failed to create " + FFM_PAGE_ADVISOR, e.getCause());
                }
            } catch (final ReflectiveOperationException e) {
                throw new IllegalStateException("Failed to create " + FFM_PAGE_ADVISOR, e);
            }
            ADVISOR = advisor;
            FAILURE = failure;
        }
    }
}
