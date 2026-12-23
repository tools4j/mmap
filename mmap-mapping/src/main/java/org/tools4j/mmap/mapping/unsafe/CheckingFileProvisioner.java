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

/**
 * Provisioner of a file opened without lock file, read-only or writable at its min size already: never initialised
 * or extended, only checked as for a reader.
 */
final class CheckingFileProvisioner implements FileProvisioner {
    private final File file;
    private final long minFileSize;
    private final PreAccessHook hook;

    CheckingFileProvisioner(final File file, final long minFileSize, final PreAccessHook hook) {
        this.file = requireNonNull(file);
        this.minFileSize = minFileSize;
        this.hook = requireNonNull(hook);
    }

    @Override
    public void open(final LockFile lock, final RandomAccessFile raf) throws IOException {
        final long size = raf.length();
        if (size < minFileSize) {
            throw new IllegalArgumentException("Invalid file, expected file of size at least " + minFileSize +
                    " but found only " + size + ": " + file);
        }
        hook.onOpen(file, raf.getChannel(), minFileSize);
    }

    @Override
    public void extend(final LockFile lock, final RandomAccessFile raf, final long currentSize, final long size) {
        throw new IllegalStateException("File opened without lock file cannot be extended: " + file);
    }

    @Override
    public String toString() {
        return "CheckingFileProvisioner:file=" + file;
    }
}
