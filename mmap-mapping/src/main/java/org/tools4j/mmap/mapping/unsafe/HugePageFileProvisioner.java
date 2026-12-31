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
package org.tools4j.mmap.mapping.unsafe;

import org.tools4j.mmap.core.internal.FileChannels;
import org.tools4j.mmap.core.internal.LockFile;
import org.tools4j.mmap.mapping.api.PreAccessHook;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateHugePageMultiple;
import static org.tools4j.mmap.mapping.unsafe.FileProvisioner.ensureSize;

/**
 * Provisioner of a writable file on hugetlbfs, which has no write(2), takes file sizes in multiples of its huge page
 * size only, and whose kernel zeroes new pages itself: zero filled space is allocated natively where possible, which
 * reserves the huge pages, else only added; a hook is invoked unless zero filling, and must not write.
 */
final class HugePageFileProvisioner implements FileProvisioner {
    private final File file;
    private final long minFileSize;
    private final long hugePageSize;
    private final PreAccessHook hook;
    private final boolean zeroFill;
    private final boolean withoutNativeAccess;

    /**
     * Constructor.
     *
     * @param file                the file
     * @param minFileSize         the min file size, a multiple of the huge page size
     * @param hugePageSize        the huge page size of hugetlbfs
     * @param hook                the hook of the initialiser, invoked unless zero filling
     * @param zeroFill            true if the initialiser is zero filling, allocating natively where possible
     * @param withoutNativeAccess true to allocate natively also without native access, as zero fill method FALLOCATE
     * @throws IllegalArgumentException if the min file size is not a multiple of the huge page size
     */
    HugePageFileProvisioner(final File file,
                            final long minFileSize,
                            final long hugePageSize,
                            final PreAccessHook hook,
                            final boolean zeroFill,
                            final boolean withoutNativeAccess) {
        validateHugePageMultiple("Min file size", minFileSize, hugePageSize, file);
        this.file = requireNonNull(file);
        this.minFileSize = minFileSize;
        this.hugePageSize = hugePageSize;
        this.hook = requireNonNull(hook);
        this.zeroFill = zeroFill;
        this.withoutNativeAccess = withoutNativeAccess;
    }

    @Override
    public void open(final LockFile lock, final RandomAccessFile raf) throws IOException {
        final long currentSize = raf.length();
        if (zeroFill) {
            allocate(lock, raf, currentSize, minFileSize);
        } else {
            hook.onOpen(file, raf.getChannel(), minFileSize);
        }
        ensureSize(raf, minFileSize);
    }

    @Override
    public void extend(final LockFile lock, final RandomAccessFile raf, final long currentSize, final long size)
            throws IOException {
        validateHugePageMultiple("File size", size, hugePageSize, file);
        if (zeroFill) {
            allocate(lock, raf, currentSize, size);
        } else {
            hook.onExtend(file, raf.getChannel(), size);
        }
        ensureSize(raf, size);
    }

    private void allocate(final LockFile lock, final RandomAccessFile raf, final long currentSize, final long size)
            throws IOException {
        if (currentSize < size) {
            FileChannels.allocate(lock, raf.getChannel(), currentSize, size - currentSize, withoutNativeAccess);
        }
    }

    @Override
    public String toString() {
        return "HugePageFileProvisioner:file=" + file + "|hugePageSize=" + hugePageSize;
    }
}
