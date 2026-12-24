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
import org.tools4j.mmap.core.base.LifecycleListener;
import org.tools4j.mmap.core.config.CoreConfigurations;
import org.tools4j.mmap.core.internal.FileChannels;
import org.tools4j.mmap.core.unsafe.Unsafe;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.FileInitialiser;
import org.tools4j.mmap.mapping.config.MappingConfigurations;

import java.io.File;
import java.nio.channels.FileChannel;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.core.internal.Validations.validateNotClosed;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_ADDRESS;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_POSITION;

/**
 * A {@link FileMapper} for a file of fixed, pre-allocated size.
 * <p>
 * <b>Note:</b> This class is <b>thread safe</b>; {@code map} and {@code unmap} may be called concurrently from
 * multiple threads.
 */
@Unsafe
public class FixedSizeFileMapper implements FileMapper, Describable {
    private final File file;
    private final long fileSize;
    private final AccessMode accessMode;
    private final FileHandle fileHandle;
    private final PreToucher preToucher;

    public FixedSizeFileMapper(final File file, 
                               final long fileSize, 
                               final AccessMode accessMode,
                               final FileInitialiser fileInitialiser) {
        this(file, fileSize, accessMode, fileInitialiser, MappingConfigurations.defaultLifecycleListener(),
                CoreConfigurations.defaultErrorListener());
    }

    public FixedSizeFileMapper(final File file,
                               final long fileSize,
                               final AccessMode accessMode,
                               final FileInitialiser fileInitialiser,
                               final LifecycleListener lifecycleListener,
                               final ErrorListener errorListener) {
        this(file, FileHandle.lockFileFor(accessMode, file), fileSize, accessMode, fileInitialiser, lifecycleListener,
                errorListener);
    }

    /**
     * Constructor for a file guarded by the given lock file, the one of its stream if it is a rolling file.
     *
     * @param file              the file
     * @param lockFile          the lock file guarding the file, ignored in read-only mode; null for a writable file
     *                          that exists with at least the file size already, which is then never created,
     *                          initialised or extended, so that no lock file is created for it
     * @param fileSize          the file size
     * @param accessMode        the access mode
     * @param fileInitialiser   the file initialiser
     * @param lifecycleListener the lifecycle listener
     * @param errorListener     the error listener
     */
    public FixedSizeFileMapper(final File file,
                               final File lockFile,
                               final long fileSize,
                               final AccessMode accessMode,
                               final FileInitialiser fileInitialiser,
                               final LifecycleListener lifecycleListener,
                               final ErrorListener errorListener) {
        this.file = requireNonNull(file);
        this.fileSize = fileSize;
        this.accessMode = requireNonNull(accessMode);
        this.preToucher = new PreToucher(this, file, accessMode != AccessMode.READ_ONLY,
                MappingConfigurations.defaultPreTouchMode(), errorListener);
        this.fileHandle = new FileHandle(this, accessMode, file, lockFile, fileInitialiser, fileSize,
                MappingConfigurations.defaultZeroFillMode(), MappingConfigurations.defaultHugePageAdvice(),
                lifecycleListener, errorListener);
        fileHandle.ensureOpen();
    }

    public File file() {
        return file;
    }

    public long fileSize() {
        return fileSize;
    }

    @Override
    public long mappingLimit() {
        return fileSize;
    }

    @Override
    public AccessMode accessMode() {
        return accessMode;
    }

    @Override
    public long map(final long position, final int length, final MappingMode mode) {
        assert position >= 0;
        assert length >= 0;
        if (position + length > fileSize) {
            if (mode == MappingMode.MAP_IF_EXISTS && accessMode != AccessMode.READ_ONLY) {
                return NULL_ADDRESS;
            }
            throw new IllegalArgumentException("Attempt to map [" + position + ", " + (position + length - 1) + "] " +
                    "exceeds fixed file size " + fileSize + " for file " + file);
        }
        //NOTE: relying on fileHandle's closed check
        final FileChannel channel = fileHandle.channel();
        if (channel == null) {
            throw new IllegalStateException("Failed to open file channel for file " + file);
        }
        final long address = FileChannels.map(channel, accessMode.mapMode(), position, length);
        final int touchLength = fileHandle.adviseHugePages(position, address, length);
        if (mode == MappingMode.MAP_AND_TOUCH) {
            preToucher.preTouch(position, touchLength, address);
        }
        return address;
    }

    @Override
    public void unmap(final long position, final long address, final int length) {
        assert address > NULL_ADDRESS;
        assert position > NULL_POSITION;
        validateNotClosed(this);
        FileChannels.unmap(address, length);
    }

    @Override
    public void sync(final long position, final long address, final int offset, final int length) {
        assert position >= 0;
        validateNotClosed(this);
        final FileChannel channel = fileHandle.channel();
        if (channel == null) {
            throw new IllegalStateException("Failed to open file channel for file " + file);
        }
        FileChannels.force(channel, address + offset, length);
    }

    public boolean isClosed() {
        return fileHandle.isClosed();
    }

    @Override
    public void close() {
        fileHandle.closeIfOpened();
    }

    @Override
    public StringBuilder describeTo(final StringBuilder sb) {
        return sb.append("FixedSizeFileMapper")
                .append(":file=").append(file.getPath())
                .append("|fileSize=").append(fileSize)
                .append("|accessMode=").append(accessMode)
                .append("|closed=").append(isClosed());
    }

    @Override
    public String toString() {
        return Describable.describe(this);
    }
}
