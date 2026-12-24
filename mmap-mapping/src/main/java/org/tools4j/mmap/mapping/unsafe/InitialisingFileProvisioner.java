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

import org.tools4j.mmap.core.internal.LockFile;
import org.tools4j.mmap.mapping.api.PreAccessHook;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.mapping.unsafe.FileProvisioner.ensureSize;

/**
 * Provisioner of a writable file on a standard file system: new space is allocated in huge pages by the huge page
 * allocator or natively by the zero fill allocator where possible, else initialised by the hook, and added without
 * writing where the hook left it out.
 */
final class InitialisingFileProvisioner implements FileProvisioner {
    private final File file;
    private final long minFileSize;
    private final PreAccessHook hook;
    private final HugePageAllocator hugePageAllocator;
    private final ZeroFillAllocator zeroFillAllocator;

    InitialisingFileProvisioner(final File file,
                                final long minFileSize,
                                final PreAccessHook hook,
                                final HugePageAllocator hugePageAllocator,
                                final ZeroFillAllocator zeroFillAllocator) {
        this.file = requireNonNull(file);
        this.minFileSize = minFileSize;
        this.hook = requireNonNull(hook);
        this.hugePageAllocator = requireNonNull(hugePageAllocator);
        this.zeroFillAllocator = requireNonNull(zeroFillAllocator);
    }

    @Override
    public void open(final LockFile lock, final RandomAccessFile raf) throws IOException {
        if (!allocate(lock, raf, raf.length(), minFileSize)) {
            hook.onOpen(file, raf.getChannel(), minFileSize);
        }
        ensureSize(raf, minFileSize);
    }

    @Override
    public void extend(final LockFile lock, final RandomAccessFile raf, final long currentSize, final long size)
            throws IOException {
        if (!allocate(lock, raf, currentSize, size)) {
            hook.onExtend(file, raf.getChannel(), size);
        }
        ensureSize(raf, size);
    }

    private boolean allocate(final LockFile lock, final RandomAccessFile raf, final long currentSize, final long size)
            throws IOException {
        return hugePageAllocator.allocate(raf, currentSize, size) ||
                zeroFillAllocator.allocate(lock, raf.getChannel(), currentSize, size);
    }

    @Override
    public String toString() {
        return "InitialisingFileProvisioner:file=" + file;
    }
}
