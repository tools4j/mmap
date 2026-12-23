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

import java.io.IOException;
import java.io.RandomAccessFile;

/**
 * Provides the space of a file when it is opened and extended, or checks it if the file is only read, chosen by
 * {@link FileProvisioning} for a file and its file system when the file is opened.
 */
interface FileProvisioner {
    /**
     * Invoked when the file is opened, initialising a writable file up to its min size, or checking a file opened
     * without lock file.
     *
     * @param lock the lock of the lock file, held exclusively, or null if the file was opened without one
     * @param raf  the opened file
     * @throws IOException if initialising or checking the file fails
     */
    void open(LockFile lock, RandomAccessFile raf) throws IOException;

    /**
     * Extends the writable file to the given size, initialising the new space.
     *
     * @param lock        the lock of the lock file, held exclusively
     * @param raf         the opened file
     * @param currentSize the current file size, smaller than the given size
     * @param size        the new file size
     * @throws IOException if extending the file fails
     */
    void extend(LockFile lock, RandomAccessFile raf, long currentSize, long size) throws IOException;

    /** Extends the file without writing if initialising left it shorter than the size, never truncating it */
    static void ensureSize(final RandomAccessFile raf, final long size) throws IOException {
        if (raf.length() < size) {
            raf.setLength(size);
        }
    }
}
