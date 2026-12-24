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

import org.tools4j.mmap.core.internal.FileChannels;
import org.tools4j.mmap.core.internal.PageAdviceResult;
import org.tools4j.mmap.core.internal.Pages;
import org.tools4j.mmap.core.unsafe.Unsafe;
import org.tools4j.mmap.mapping.api.FileInitialiser;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel.MapMode;

import static java.util.Objects.requireNonNull;

/**
 * Allocates new space of a writable file on {@code tmpfs} mounted with {@code huge=advise} in transparent huge pages,
 * if its mappings are advised to use them and the file is initialised by {@link FileInitialiser#ZERO}: through a
 * temporary mapping of whole huge pages, advised {@code MADV_HUGEPAGE} and populated, as {@code fallocate} allocates
 * small pages there; the pages stay huge for later mappings. Other mounts are left to {@code fallocate}, which
 * allocates as their huge option decides. A huge page beyond the end of the file is allocated whole, for the file to
 * grow into.
 */
@Unsafe
final class HugePageAllocator {
    private final File file;
    private final HugePageAdvisor advisor;
    private final boolean allocates;

    /**
     * Constructor.
     *
     * @param file            the file
     * @param fileInitialiser the initialiser of the file, allocating for {@link FileInitialiser#ZERO} only
     * @param advisor         the huge page advisor of the file, allocating only if advised huge on tmpfs mounted
     *                        with {@code huge=advise}
     */
    HugePageAllocator(final File file, final FileInitialiser fileInitialiser, final HugePageAdvisor advisor) {
        this.file = requireNonNull(file);
        this.advisor = requireNonNull(advisor);
        this.allocates = fileInitialiser == FileInitialiser.ZERO && advisor.hugeOnAdviceOnlyTmpfs() &&
                advisor.hugePageSize() > 0;
    }

    /**
     * Allocates the new space in huge pages while holding the exclusive lock, extending the file, if advised huge on
     * tmpfs mounted with {@code huge=advise} and the file is initialised by {@link FileInitialiser#ZERO}; space of
     * less than a huge page in a file smaller than one is left to the other allocators, so that small files take no
     * huge page.
     *
     * @param raf         the file
     * @param currentSize the current file size, the start of the new space
     * @param size        the new file size
     * @return true if allocated, false if not, leaving the file size unchanged
     * @throws IOException if populating fails, for instance if the tmpfs is full, leaving the file size unchanged
     */
    boolean allocate(final RandomAccessFile raf, final long currentSize, final long size) throws IOException {
        final long hugePageSize = advisor.hugePageSize();
        if (!allocates || currentSize >= size || size < hugePageSize) {
            return false;
        }
        final long start = currentSize - currentSize % hugePageSize;
        final long length = (size - start + hugePageSize - 1) / hugePageSize * hugePageSize;
        //mapping beyond the end of the file is legal, only accessing it faults
        final long address = FileChannels.map(raf.getChannel(), MapMode.READ_WRITE, start, length);
        try {
            final PageAdviceResult advice = Pages.adviseHugePages(address, length, true,
                    advisor.withoutNativeAccess());
            if (advice != PageAdviceResult.ADVISED) {
                advisor.warn(advice);
                return false;
            }
            raf.setLength(size);
            final PageAdviceResult population = Pages.populate(address, size - start, true,
                    advisor.withoutNativeAccess());
            if (population == PageAdviceResult.ADVISED) {
                return true;
            }
            raf.setLength(currentSize);
            if (population.unsupported()) {
                return false;
            }
            throw new IOException("Failed to allocate the space of file " + file + " from " + currentSize + " to " +
                    size + " in huge pages, populating failed, the tmpfs may be full");
        } finally {
            FileChannels.unmap(address, length);
        }
    }

    @Override
    public String toString() {
        return "HugePageAllocator:file=" + file + "|allocates=" + allocates;
    }
}
