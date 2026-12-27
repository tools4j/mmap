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
import org.tools4j.mmap.core.internal.PageAdviceResult;
import org.tools4j.mmap.core.internal.Pages;
import org.tools4j.mmap.core.unsafe.MemoryAccess;
import org.tools4j.mmap.core.unsafe.SystemMemoryAccess;
import org.tools4j.mmap.core.unsafe.Unsafe;
import org.tools4j.mmap.mapping.config.PreTouchMethod;

import java.io.File;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.core.internal.Pages.PAGE_SIZE;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_ADDRESS;
import static org.tools4j.mmap.mapping.config.MappingConfigurations.PRE_TOUCH_PROPERTY;

/**
 * Pre-touches the pages of a file mapper's mappings the first time a position is mapped, tracked by a forward
 * high-water mark: populates them through {@code madvise} as the {@link PreTouchMethod} and platform allow, and
 * otherwise touches them, writing to writable pages and reading read-only ones, warning as the method asks for.
 */
@Unsafe
final class PreToucher {
    /** The page population results reported once per JVM, as bits by ordinal */
    private static final AtomicInteger REPORTED_POPULATIONS = new AtomicInteger();

    private final Describable owner;
    private final File file;
    private final boolean writable;
    private final PreTouchMethod preTouchMethod;
    private final ErrorListener errorListener;
    private final AtomicLong touchedSize = new AtomicLong();

    /**
     * Constructor.
     *
     * @param owner         the file mapper whose mappings are pre-touched, the source of warnings
     * @param file          the file, for reference in warnings
     * @param writable      whether the mappings are writable, so that pages are touched by writing
     * @param preTouchMethod  how to pre-touch
     * @param errorListener the listener warned when pages are touched instead of populated
     */
    PreToucher(final Describable owner,
               final File file,
               final boolean writable,
               final PreTouchMethod preTouchMethod,
               final ErrorListener errorListener) {
        this.owner = requireNonNull(owner);
        this.file = requireNonNull(file);
        this.writable = writable;
        this.preTouchMethod = requireNonNull(preTouchMethod);
        this.errorListener = requireNonNull(errorListener);
    }

    void preTouch(final long position, final int length, final long address) {
        if (address == NULL_ADDRESS) {
            return;
        }
        final long end = position + length;
        long touched = touchedSize.get();
        if (end <= touched) {
            return;
        }
        while (!touchedSize.compareAndSet(touched, end)) {
            touched = touchedSize.get();
            if (end <= touched) {
                return;
            }
        }
        if (preTouchMethod == PreTouchMethod.TOUCH ||
                !populatedOrFailed(address, length, writable, preTouchMethod, owner, file, errorListener)) {
            touch(address, length, writable);
        }
    }

    /**
     * Populates the pages through madvise, returning true if populated, or if populating failed, for instance beyond
     * the end of the file, where touching would fault, and false if madvise could not be used, so that the pages are
     * still to be touched; warns as the pre-touch method asks for, once per JVM and cause
     */
    static boolean populatedOrFailed(final long address, final long length, final boolean writable,
                                     final PreTouchMethod preTouchMethod, final Describable source, final File file,
                                     final ErrorListener errorListener) {
        final PageAdviceResult population = Pages.populate(address, length, writable,
                preTouchMethod == PreTouchMethod.MADVISE);
        if (!population.unsupported()) {
            return true;
        }
        if (warns(preTouchMethod, population) && firstReport(population)) {
            errorListener.onWarning(source, "Pre-touching does not use madvise, as " + population.description() +
                    ", for file " + file + " and others: pages are touched instead; set " + PRE_TOUCH_PROPERTY +
                    "=TOUCH to touch without warning");
        }
        return false;
    }

    /**
     * Touches the pages of the given range of a mapping, faulting them in: writes to each page of a writable mapping
     * without changing it, also while other threads or processes write to it, as adding zero always writes, unlike a
     * compare-and-set failing on aarch64 without LSE; reads each page of a read-only one, an opaque read the compiler
     * does not drop. Through the {@linkplain SystemMemoryAccess#instance() memory access in use}.
     *
     * @param address  the start of the range, page aligned, within a mapping
     * @param length   the length of the range, within the mapping
     * @param writable true to touch by writing, for a writable mapping, false by reading
     */
    static void touch(final long address, final long length, final boolean writable) {
        final MemoryAccess access = SystemMemoryAccess.instance();
        if (writable) {
            for (long i = 0; i < length; i += PAGE_SIZE) {
                access.getAndAddLong(address + i, 0L);
            }
        } else {
            for (long i = 0; i < length; i += PAGE_SIZE) {
                access.getLongOpaque(address + i);
            }
        }
    }

    void reset() {
        touchedSize.set(0);
    }

    /**
     * Returns true if the pre-touch method warns about the population result: AUTO only about native access not being
     * enabled, MADVISE about any reason for not using madvise
     */
    static boolean warns(final PreTouchMethod preTouchMethod, final PageAdviceResult population) {
        return switch (population) {
            case ADVISED, FAILED -> false;
            case NATIVE_ACCESS_DISABLED -> preTouchMethod != PreTouchMethod.TOUCH;
            case JDK_UNSUPPORTED, PLATFORM_UNSUPPORTED, NATIVE_ACCESS_DENIED, KERNEL_UNSUPPORTED ->
                    preTouchMethod == PreTouchMethod.MADVISE;
        };
    }

    /** Returns true the first time per JVM for the given population result */
    private static boolean firstReport(final PageAdviceResult population) {
        final int bit = 1 << population.ordinal();
        int reported;
        do {
            reported = REPORTED_POPULATIONS.get();
            if ((reported & bit) != 0) {
                return false;
            }
        } while (!REPORTED_POPULATIONS.compareAndSet(reported, reported | bit));
        return true;
    }
}
