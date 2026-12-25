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
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.FileInitialiser;
import org.tools4j.mmap.mapping.api.PreAccessHook;
import org.tools4j.mmap.mapping.config.ZeroFillMode;

import java.io.File;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.mapping.config.MappingConfigurations.ZERO_FILL_PROPERTY;

/**
 * Chooses the {@link FileProvisioner} of a file when it is opened, by the access mode and the file system of the file.
 */
final class FileProvisioning {
    private final Describable owner;
    private final FileInitialiser fileInitialiser;
    private final long minFileSize;
    private final ZeroFillMode zeroFillMode;
    private final ErrorListener errorListener;

    /**
     * Constructor.
     *
     * @param owner           the file mapper owning the file, the source of warnings
     * @param fileInitialiser the initialiser providing the hook invoked when the file is opened or extended
     * @param minFileSize     the min size to set for a writable file and to expect for a read-only file, or zero for
     *                        none
     * @param zeroFillMode    how new space is filled if the initialiser is {@link FileInitialiser#ZERO}
     * @param errorListener   the listener warned when new space is filled with zeros, not allocated natively as the
     *                        zero fill mode asks for
     */
    FileProvisioning(final Describable owner,
                     final FileInitialiser fileInitialiser,
                     final long minFileSize,
                     final ZeroFillMode zeroFillMode,
                     final ErrorListener errorListener) {
        this.owner = requireNonNull(owner);
        this.fileInitialiser = requireNonNull(fileInitialiser);
        this.minFileSize = minFileSize;
        this.zeroFillMode = requireNonNull(zeroFillMode);
        this.errorListener = requireNonNull(errorListener);
    }

    /**
     * Returns the provisioner for the file, to be opened, invoked before the file is created.
     *
     * @param file       the file
     * @param accessMode the access mode the file is opened with, read-only also for a writable file opened without
     *                   lock file, which is then never created, initialised or extended, only checked
     * @param advisor    the huge page advisor of the file
     * @return the provisioner of the file
     * @throws java.io.UncheckedIOException if the file system of the file cannot be determined
     * @throws IllegalArgumentException if the file cannot be provisioned on its file system, as on hugetlbfs
     */
    FileProvisioner forFile(final File file, final AccessMode accessMode, final HugePageAdvisor advisor) {
        return forFile(file, accessMode, accessMode == AccessMode.READ_ONLY ? 0 : FileStores.hugePageSize(file),
                advisor);
    }

    /** Returns the provisioner for the file on a file system with the given huge page size, 0 unless hugetlbfs */
    FileProvisioner forFile(final File file, final AccessMode accessMode, final long hugePageSize,
                            final HugePageAdvisor advisor) {
        final PreAccessHook hook = requireNonNull(fileInitialiser.hook(accessMode));
        if (accessMode == AccessMode.READ_ONLY) {
            return new CheckingFileProvisioner(file, minFileSize, hook);
        }
        if (hugePageSize == 0) {
            final ZeroFillAllocator zeroFillAllocator = new ZeroFillAllocator(owner, accessMode, file, fileInitialiser,
                    zeroFillMode, errorListener);
            return new InitialisingFileProvisioner(file, minFileSize, hook,
                    new HugePageAllocator(file, fileInitialiser, advisor), zeroFillAllocator);
        }
        if (fileInitialiser == FileInitialiser.MINUS_ONE) {
            throw new IllegalArgumentException("File initialiser MINUS_ONE writes to the file, which hugetlbfs " +
                    "does not support: " + file);
        }
        final boolean zeroFill = fileInitialiser == FileInitialiser.ZERO;
        if (zeroFill && zeroFillMode == ZeroFillMode.WRITE) {
            throw new IllegalArgumentException("Zero fill mode WRITE writes zeros to the file, which hugetlbfs " +
                    "does not support, and its kernel zeroes new pages itself; set " + ZERO_FILL_PROPERTY +
                    " to AUTO or FALLOCATE: " + file);
        }
        return new HugePageFileProvisioner(file, minFileSize, hugePageSize, hook, zeroFill,
                zeroFillMode == ZeroFillMode.FALLOCATE);
    }
}
