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
import org.tools4j.mmap.core.concurrent.AtomicArray;
import org.tools4j.mmap.core.config.CoreConfigurations;
import org.tools4j.mmap.core.internal.FileChannels;
import org.tools4j.mmap.core.unsafe.Unsafe;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.FileInitialiser;
import org.tools4j.mmap.mapping.config.MappingConfig;
import org.tools4j.mmap.mapping.config.MappingConfigurations;
import org.tools4j.mmap.mapping.impl.ConcurrentLruCache;
import org.tools4j.mmap.mapping.impl.RollingFiles;

import java.io.File;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntFunction;

import static java.util.Objects.requireNonNull;
import static org.tools4j.mmap.core.internal.Validations.alreadyClosedException;
import static org.tools4j.mmap.core.internal.Validations.validateNotClosed;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_ADDRESS;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_POSITION;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateFilesToCreateAhead;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateMaxFileSize;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateMaxOpenFiles;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateOverlapSize;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateRegionSize;

/**
 * Splits a logical stream across multiple physical files ("rolling"), creating a new file once the current one reaches
 * its maximum size and keeping at most a configured number of files open at a time.
 * <p>
 * Every file is physically larger than the max file size by the overlap size, so that its last region can be mapped
 * with the overlap. This tail is only accessible through the last region of the file: positions beyond the max file
 * size are mapped from the next file, whose first bytes are not the ones in the tail of the previous file.
 * <p>
 * The files are shared by {@link PerThreadFileMapper}s. The factory methods return the owner; per-thread file mappers
 * for other threads are obtained via {@link FileMappers#forThread(FileMapper)}.
 * <p>
 * <b>Note:</b> {@code map} of a per-thread file mapper must be called by one thread at a time only (it maps via its own
 * {@link ConcurrentLruCache.Borrower}); {@code unmap} is thread-safe, as it needs no file access. Closing the owner
 * closes the files, after all other per-thread file mappers have stopped mapping; closing any other one only releases
 * its own resources. See {@link RollingFileMapper} for a single-threaded alternative.
 */
@Unsafe
public final class ConcurrentRollingFileMapper implements Describable {
    private static final int DEFAULT_CAPACITY = 1024;

    private final File baseFile;
    private final FileMapperFactory fileMapperFactory;
    private final long maxFileSize;
    private final int regionSize;
    private final int overlapSize;
    private final int filesToCreateAhead;
    private final int maxOpenFiles;
    private final AccessMode accessMode;
    private final StreamSyncCount streamSyncCount;
    private final LifecycleListener lifecycleListener;
    private final ErrorListener errorListener;
    private final long positionInFileMask;
    private final int positionToFileIndexShift;

    private final AtomicArray<File> files;
    private final ConcurrentLruCache<FileMapper> fileMappers;
    private final IntFunction<File> fileFactory = this::fileForIndex;
    private final IntFunction<FileMapper> eagerFileMapperFactory = index -> fileMapperForIndex(index, true);
    private final IntFunction<FileMapper> lazyFileMapperFactory = index -> fileMapperForIndex(index, false);

    private final AtomicBoolean closed = new AtomicBoolean(false);

    private ConcurrentRollingFileMapper(final File baseFile,
                                        final FileMapperFactory fileMapperFactory,
                                        final long maxFileSize,
                                        final int regionSize,
                                        final int overlapSize,
                                        final int filesToCreateAhead,
                                        final int maxOpenFiles,
                                        final AccessMode accessMode,
                                        final File lockFile,
                                        final LifecycleListener lifecycleListener,
                                        final ErrorListener errorListener) {
        requireNonNull(baseFile);
        requireNonNull(fileMapperFactory);
        validateMaxFileSize(maxFileSize);
        validateRegionSize(regionSize);
        validateOverlapSize(regionSize, overlapSize);
        validateFilesToCreateAhead(filesToCreateAhead);
        validateMaxOpenFiles(maxOpenFiles);
        requireNonNull(accessMode);
        if (maxFileSize % regionSize != 0) {
            throw new IllegalArgumentException("Invalid maxFileSize=" + maxFileSize +
                    ", must be a multiple of regionSize=" + regionSize);
        }
        if (maxOpenFiles < 2) {
            throw new IllegalArgumentException("Invalid maxOpenFiles=" + maxOpenFiles +
                    ", must be at least 2 for async mapping strategy");
        }
        if (filesToCreateAhead >= maxOpenFiles) {
            throw new IllegalArgumentException("Invalid filesToCreateAhead=" + filesToCreateAhead +
                    ", must be smaller than maxOpenFiles=" + maxOpenFiles);
        }
        this.baseFile = baseFile;
        this.fileMapperFactory = fileMapperFactory;
        this.maxFileSize = maxFileSize;
        this.regionSize = regionSize;
        this.overlapSize = overlapSize;
        this.filesToCreateAhead = filesToCreateAhead;
        this.maxOpenFiles = maxOpenFiles;
        this.accessMode = accessMode;
        this.streamSyncCount = new StreamSyncCount(this, lockFile, errorListener);
        this.lifecycleListener = requireNonNull(lifecycleListener);
        this.errorListener = requireNonNull(errorListener);
        this.positionInFileMask = maxFileSize - 1;
        this.positionToFileIndexShift = Long.SIZE - Long.numberOfLeadingZeros(maxFileSize - 1);
        this.files = new AtomicArray<>(DEFAULT_CAPACITY);
        this.fileMappers = new ConcurrentLruCache<>(maxOpenFiles);
        lifecycleListener.onOpened(this);
    }

    public static FileMapper forReadOnly(final File baseFile,
                                         final MappingConfig config) {
        return forReadOnly(baseFile, config.maxFileSize(), config.regionSize(), config.overlapSize(),
                config.maxOpenFiles(), config.fileInitialiser(), config.lifecycleListener(), config.errorListener());
    }

    public static FileMapper forReadOnly(final File baseFile,
                                         final long maxFileSize,
                                         final int regionSize,
                                         final int overlapSize,
                                         final int maxOpenFiles,
                                         final FileInitialiser fileInitialiser) {
        return forReadOnly(baseFile, maxFileSize, regionSize, overlapSize, maxOpenFiles, fileInitialiser,
                MappingConfigurations.defaultLifecycleListener(), CoreConfigurations.defaultErrorListener());
    }

    public static FileMapper forReadOnly(final File baseFile,
                                         final long maxFileSize,
                                         final int regionSize,
                                         final int overlapSize,
                                         final int maxOpenFiles,
                                         final FileInitialiser fileInitialiser,
                                         final LifecycleListener lifecycleListener,
                                         final ErrorListener errorListener) {
        requireNonNull(fileInitialiser);
        requireNonNull(lifecycleListener);
        requireNonNull(errorListener);
        return new ConcurrentRollingFileMapper(baseFile,
                (file, eager) -> new ReadOnlyFileMapper(file, fileInitialiser, lifecycleListener, errorListener),
                maxFileSize, regionSize, overlapSize, 0, maxOpenFiles, AccessMode.READ_ONLY, null, lifecycleListener,
                errorListener).newOwnerMapper();
    }

    public static FileMapper forReadWrite(final File baseFile,
                                          final AccessMode accessMode,
                                          final MappingConfig config) {
        return forReadWrite(baseFile, accessMode, config.expandFile(), config.minFileSize(), config.maxFileSize(),
                config.regionSize(), config.overlapSize(), config.filesToCreateAhead(), config.maxOpenFiles(),
                config.fileInitialiser(), config.lifecycleListener(), config.errorListener());
    }

    public static FileMapper forReadWrite(final File baseFile,
                                          final AccessMode accessMode,
                                          final boolean expandFile,
                                          final long minFileSize,
                                          final long maxFileSize,
                                          final int regionSize,
                                          final int overlapSize,
                                          final int filesToCreateAhead,
                                          final int maxOpenFiles,
                                          final FileInitialiser fileInitialiser) {
        return forReadWrite(baseFile, accessMode, expandFile, minFileSize, maxFileSize, regionSize, overlapSize,
                filesToCreateAhead, maxOpenFiles, fileInitialiser, MappingConfigurations.defaultLifecycleListener(),
                CoreConfigurations.defaultErrorListener());
    }

    public static FileMapper forReadWrite(final File baseFile,
                                          final AccessMode accessMode,
                                          final boolean expandFile,
                                          final long minFileSize,
                                          final long maxFileSize,
                                          final int regionSize,
                                          final int overlapSize,
                                          final int filesToCreateAhead,
                                          final int maxOpenFiles,
                                          final FileInitialiser fileInitialiser,
                                          final LifecycleListener lifecycleListener,
                                          final ErrorListener errorListener) {
        requireNonNull(accessMode);
        requireNonNull(fileInitialiser);
        requireNonNull(lifecycleListener);
        requireNonNull(errorListener);
        //NOTE: one lock file for all files of the stream, as only its last file grows
        final File lockFile = FileHandle.lockFileFor(accessMode, baseFile);
        final FileMapperFactory fileMapperFactory = expandFile ?
                (file, eager) -> new ExpandableSizeFileMapper(file, lockFile, minFileSize, maxFileSize,
                        regionSize, overlapSize, fileInitialiser, lifecycleListener, errorListener) :
                (file, eager) -> new FixedSizeFileMapper(file, lockFile, maxFileSize + overlapSize, accessMode,
                        eager, fileInitialiser, lifecycleListener, errorListener);
        return new ConcurrentRollingFileMapper(baseFile, fileMapperFactory, maxFileSize, regionSize, overlapSize,
                filesToCreateAhead, maxOpenFiles, accessMode, lockFile, lifecycleListener, errorListener)
                .newOwnerMapper();
    }

    private PerThreadFileMapper newOwnerMapper() {
        return new PerThreadFileMapper(true);
    }

    private File getOrCreateFile(final int fileIndex) {
        return files.computeIfAbsent(fileIndex, fileFactory);
    }

    private File fileForIndex(final int index) {
        return RollingFiles.fileForIndex(baseFile, index);
    }


    private FileMapper fileMapperForIndex(final int index, final boolean eager) {
        streamSyncCount.open();
        final File file = getOrCreateFile(index);
        return fileMapperFactory.create(file, eager);
    }

    private int positionToFileIndex(final long position) {
        final long index = position >>> positionToFileIndexShift;
        if (index <= Integer.MAX_VALUE) {
            return (int)index;
        }
        throw new IllegalArgumentException("File index exceeded for " + position + " and max file size " + maxFileSize);
    }

    private void validateRegionLength(final int length) {
        if (length != regionSize + overlapSize) {
            throw new IllegalArgumentException("Length " + length + " must match region size " + regionSize +
                    " plus overlap size " + overlapSize);
        }
    }

    private int openFiles() {
        return fileMappers.size();
    }

    //PRECONDITION: all per-thread file mappers have stopped mapping
    private void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            if (!fileMappers.removeAll()) {
                errorListener.onWarning(this, "Some files were still in use when closing");
            }
            for (int i = 0, len = files.length(); i < len; i++) {
                files.setIfPresent(i, null);
            }
            streamSyncCount.close();
        } finally {
            lifecycleListener.onClosed(this);
        }
    }

    @Override
    public StringBuilder describeTo(final StringBuilder sb) {
        return sb.append("ConcurrentRollingFileMapper")
                .append(":baseFile=").append(baseFile.getPath())
                .append("|accessMode=").append(accessMode)
                .append("|maxFileSize=").append(maxFileSize)
                .append("|regionSize=").append(regionSize)
                .append("|overlapSize=").append(overlapSize)
                .append("|filesToCreateAhead=").append(filesToCreateAhead)
                .append("|maxOpenFiles=").append(maxOpenFiles)
                .append("|openFiles=").append(openFiles())
                .append("|closed=").append(closed.getAcquire());
    }

    @Override
    public String toString() {
        return Describable.describe(this);
    }

    /**
     * Per-thread file mapper over the shared files: {@code map} must be called by one thread at a time only,
     * {@code unmap} is thread-safe.
     */
    final class PerThreadFileMapper implements FileMapper {
        private final ConcurrentLruCache.Borrower<FileMapper> borrower = fileMappers.newBorrower();
        private final boolean owner;

        private PerThreadFileMapper(final boolean owner) {
            this.owner = owner;
        }

        /**
         * Returns a new per-thread file mapper for use by another thread, released when the owner is closed.
         * @see FileMappers#forThread(FileMapper)
         */
        PerThreadFileMapper newSibling() {
            validateNotClosed(this);
            return new PerThreadFileMapper(false);
        }

        int openFiles() {
            return ConcurrentRollingFileMapper.this.openFiles();
        }

        @Override
        public AccessMode accessMode() {
            return accessMode;
        }

        @Override
        public File file() {
            return baseFile;
        }

        @Override
        public long mappingLimit() {
            return Long.MAX_VALUE;
        }

        @Override
        public long map(final long position, final int length, final MappingMode mode) {
            if (position < 0) {
                return NULL_ADDRESS;
            }
            validateRegionLength(length);
            validateNotClosed(this);
            final int fileIndex = positionToFileIndex(position);
            FileMapper mapperForIndex = borrower.tryAcquire(fileIndex);
            if (mapperForIndex == null) {
                //NOTE: read-only mappers never create files, read-write ones not when mapping only if the region exists
                final boolean ifExists = mode == MappingMode.MAP_IF_EXISTS && accessMode != AccessMode.READ_ONLY;
                if ((ifExists || accessMode == AccessMode.READ_ONLY) && !getOrCreateFile(fileIndex).exists()) {
                    return NULL_ADDRESS;
                }
                //NOTE: pre-create next files first, furthest first, before acquiring fileIndex itself: this way
                //      fileIndex is never exposed to eviction while its own pre-create batch runs, and the nearest
                //      (soonest-needed) pre-created file ends up most-recently-used, i.e. least likely to be
                //      evicted under pressure
                for (int i = ifExists ? 0 : filesToCreateAhead; i >= 1; i--) {
                    borrower.createIfAbsent(fileIndex + i, eagerFileMapperFactory);
                }
                mapperForIndex = borrower.acquire(fileIndex, ifExists ? lazyFileMapperFactory :
                        eagerFileMapperFactory);
            }
            try {
                return mapperForIndex.map(position & positionInFileMask, length, mode);
            } finally {
                borrower.release();
            }
        }

        @Override
        public void unmap(final long position, final long address, final int length) {
            assert address > NULL_ADDRESS;
            assert position > NULL_POSITION;
            validateRegionLength(length);
            if (closed.getAcquire()) {
                throw alreadyClosedException(this);
            }
            //NOTE: unmapping needs no file mapper, the mapping outlives the file if it was evicted meanwhile; hence
            //      also thread-safe, e.g. for async unmapping via the owner
            FileChannels.unmap(address, length);
        }

        @Override
        public void sync(final long position, final long address, final int offset, final int length) {
            assert position >= 0;
            validateNotClosed(this);
            if (accessMode == AccessMode.READ_ONLY) {
                return;
            }
            final int fileIndex = positionToFileIndex(position);
            FileMapper mapperForIndex = borrower.tryAcquire(fileIndex);
            if (mapperForIndex == null) {
                //NOTE: the file was evicted after mapping, the mapping outliving it, and is opened again for its
                //      channel, but never created, as it then cannot have been mapped
                final File file = getOrCreateFile(fileIndex);
                if (!file.exists()) {
                    throw new IllegalStateException("File " + file + " of the mapping at position " + position +
                            " to sync does not exist");
                }
                mapperForIndex = borrower.acquire(fileIndex, lazyFileMapperFactory);
            }
            try {
                mapperForIndex.sync(position & positionInFileMask, address, offset, length);
            } finally {
                borrower.release();
            }
        }

        @Override
        public long syncCount() {
            return streamSyncCount.get();
        }

        @Override
        public long nextFilePosition(final long position) {
            assert position >= 0;
            validateNotClosed(this);
            return getOrCreateFile(positionToFileIndex(position)).exists()
                    ? (position & ~positionInFileMask) + maxFileSize : NULL_POSITION;
        }

        @Override
        public boolean isClosed() {
            return closed.getAcquire() || borrower.isClosed();
        }

        /** Closes the files if this is the owner, otherwise releases only this per-thread file mapper */
        @Override
        public void close() {
            if (!borrower.isClosed()) {
                borrower.close();
                if (owner) {
                    ConcurrentRollingFileMapper.this.close();
                }
            }
        }

        @Override
        public String toString() {
            return ConcurrentRollingFileMapper.this + "|owner=" + owner;
        }
    }
}
