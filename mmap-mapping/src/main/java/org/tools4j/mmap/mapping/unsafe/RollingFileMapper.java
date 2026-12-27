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
import org.tools4j.mmap.mapping.config.MappingConfig;
import org.tools4j.mmap.mapping.config.MappingConfigurations;
import org.tools4j.mmap.mapping.impl.RollingFiles;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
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
 * A {@link FileMapper} that splits a logical stream across multiple physical files ("rolling"), creating a new file
 * once the current one reaches its maximum size and keeping at most a configured number of files open at a time.
 * <p>
 * Every file is physically larger than the max file size by the overlap size, so that its last region can be mapped
 * with the overlap. This tail is only accessible through the last region of the file: positions beyond the max file
 * size are mapped from the next file, whose first bytes are not the ones in the tail of the previous file.
 * <p>
 * <b>Note:</b> {@code map} is <b>not thread safe</b> and must only be called from a single thread; {@code unmap} is
 * thread-safe (it needs no file access), e.g. for async unmapping. See {@link ConcurrentRollingFileMapper} for an
 * alternative with thread-safe mapping, as required for async mapping.
 */
@Unsafe
public class RollingFileMapper implements FileMapper, Describable {
    private static final int DEFAULT_CAPACITY = 1024;

    private final File baseFile;
    private final Function<? super File, ? extends FileMapper> fileMapperFactory;
    private final long maxFileSize;
    private final int regionSize;
    private final int overlapSize;
    private final int filesToCreateAhead;
    private final int maxOpenFiles;
    private final AccessMode accessMode;
    private final StreamSyncCount streamSyncCount;
    private final LifecycleListener lifecycleListener;
    private final long positionInFileMask;
    private final int positionToFileIndexShift;

    private final List<File> files = new ArrayList<>(DEFAULT_CAPACITY);
    private final List<FileMapper> fileMappers = new ArrayList<>(DEFAULT_CAPACITY);
    private long[] timeStamps = new long[DEFAULT_CAPACITY];
    private final IntFunction<File> fileFactory = this::fileForIndex;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private long clock;
    private int openFiles;

    private RollingFileMapper(final File baseFile,
                              final Function<? super File, ? extends FileMapper> fileMapperFactory,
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
        this.positionInFileMask = maxFileSize - 1;
        this.positionToFileIndexShift = Long.SIZE - Long.numberOfLeadingZeros(maxFileSize - 1);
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
        return new RollingFileMapper(baseFile,
                file -> new ReadOnlyFileMapper(file, fileInitialiser, lifecycleListener, errorListener),
                maxFileSize, regionSize, overlapSize, 0, maxOpenFiles, AccessMode.READ_ONLY, null, lifecycleListener,
                errorListener);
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
        final Function<File, FileMapper> fileMapperFactory = expandFile ?
                file -> new ExpandableSizeFileMapper(file, lockFile, minFileSize, maxFileSize, regionSize,
                        overlapSize, fileInitialiser, lifecycleListener, errorListener) :
                file -> new FixedSizeFileMapper(file, lockFile, maxFileSize + overlapSize, accessMode,
                        fileInitialiser, lifecycleListener, errorListener);
        return new RollingFileMapper(baseFile, fileMapperFactory, maxFileSize, regionSize, overlapSize,
                filesToCreateAhead, maxOpenFiles, accessMode, lockFile, lifecycleListener, errorListener);
    }

    private File getOrCreateFile(final int fileIndex) {
        File file;
        if (fileIndex < files.size() && (file = files.get(fileIndex)) != null) {
            return file;
        }
        for (int i = files.size(); i <= fileIndex; i++) {
            files.add(null);
        }
        file = fileFactory.apply(fileIndex);
        files.set(fileIndex, file);
        return file;
    }

    private FileMapper getOrCreateFileMapper(final int fileIndex) {
        final FileMapper fileMapper;
        if (fileIndex < fileMappers.size() && (fileMapper = fileMappers.get(fileIndex)) != null) {
            return fileMapper;
        }
        return createFileMapper(fileIndex, getOrCreateFile(fileIndex));
    }

    private FileMapper createFileMapper(final int fileIndex, final File fileForIndex) {
        streamSyncCount.open();
        final FileMapper fileMapper = fileMapperFactory.apply(fileForIndex);
        for (int i = fileMappers.size(); i <= fileIndex; i++) {
            fileMappers.add(null);
        }
        fileMappers.set(fileIndex, fileMapper);
        if (fileIndex >= timeStamps.length) {
            timeStamps = Arrays.copyOf(timeStamps, Math.max(fileIndex + 1, 2 * timeStamps.length));
        }
        timeStamps[fileIndex] = ++clock;
        openFiles++;
        if (isClosed()) {
            close(fileIndex);
            return null;
        }
        return fileMapper;
    }

    private int lruFileIndex() {
        long lruTime = Long.MAX_VALUE;
        int lruIndex = -1;
        for (int fileIndex = 0; fileIndex < fileMappers.size(); fileIndex++) {
            if (fileMappers.get(fileIndex) != null) {
                final long timeStamp = timeStamps[fileIndex];
                if (timeStamp < lruTime) {
                    lruTime = timeStamp;
                    lruIndex = fileIndex;
                }
            }
        }
        return lruIndex;
    }

    private void touch(final int fileIndex) {
        timeStamps[fileIndex] = ++clock;
    }

    private File fileForIndex(final int index) {
        return RollingFiles.fileForIndex(baseFile, index);
    }


    private int positionToFileIndex(final long position) {
        final long index = position >>> positionToFileIndexShift;
        if (index <= Integer.MAX_VALUE) {
            return (int)index;
        }
        throw new IllegalArgumentException("File index exceeded for " + position + " and max file size " + maxFileSize);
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
        validateNotClosed(this);
        if (position < 0) {
            return NULL_ADDRESS;
        }
        if (length != regionSize + overlapSize) {
            throw new IllegalArgumentException("Length " + length + " must match region size " + regionSize +
                    " plus overlap size " + overlapSize);
        }

        final int fileIndex = positionToFileIndex(position);
        FileMapper mapperForIndex = fileIndex < fileMappers.size() ? fileMappers.get(fileIndex) : null;
        if (mapperForIndex == null) {
            if (isClosed()) {
                return NULL_ADDRESS;
            }
            final File file = getOrCreateFile(fileIndex);
            //NOTE: read-only mappers never create files, read-write ones not when mapping only if the region exists
            final boolean ifExists = mode == MappingMode.MAP_IF_EXISTS && accessMode != AccessMode.READ_ONLY;
            if ((ifExists || accessMode == AccessMode.READ_ONLY) && !file.exists()) {
                return NULL_ADDRESS;
            }
            mapperForIndex = createFileMapper(fileIndex, file);
            closeFilesIfNecessary();

            //NOTE: pre-create next files, furthest first, so the nearest (soonest-needed) one ends up
            //      most-recently-touched, i.e. least likely to be closed under pressure
            FileMapper mapper = mapperForIndex;
            for (int i = ifExists ? 0 : filesToCreateAhead; i >= 1 && mapper != null; i--) {
                mapper = getOrCreateFileMapper(fileIndex + i);
                if (openFiles > maxOpenFiles) {
                    touch(fileIndex);//prevent closing the one we actually want
                    closeFilesIfNecessary();
                }
            }
            if (mapperForIndex == null) {
                return NULL_ADDRESS;
            }
        } else {
            touch(fileIndex);
        }
        final long positionWithinFile = position & positionInFileMask;
        return mapperForIndex.map(positionWithinFile, length, mode);
    }

    @Override
    public void unmap(final long position, final long address, final int length) {
        assert address > NULL_ADDRESS;
        assert position > NULL_POSITION;
        validateNotClosed(this);
        if (length != regionSize + overlapSize) {
            throw new IllegalArgumentException("Length " + length + " must match region size " + regionSize +
                    " plus overlap size " + overlapSize);
        }
        //NOTE: unmapping needs no file mapper, the mapping outlives the file if it was closed meanwhile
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
        FileMapper mapperForIndex = fileIndex < fileMappers.size() ? fileMappers.get(fileIndex) : null;
        if (mapperForIndex == null) {
            //NOTE: the file was closed after mapping, the mapping outliving it, and is opened again for its channel,
            //      but never created, as it then cannot have been mapped
            final File file = getOrCreateFile(fileIndex);
            if (!file.exists()) {
                throw new IllegalStateException("File " + file + " of the mapping at position " + position +
                        " to sync does not exist");
            }
            mapperForIndex = createFileMapper(fileIndex, file);
            if (mapperForIndex == null) {
                throw alreadyClosedException(this);
            }
            closeFilesIfNecessary();
        } else {
            touch(fileIndex);
        }
        mapperForIndex.sync(position & positionInFileMask, address, offset, length);
    }

    @Override
    public long syncCount() {
        return streamSyncCount.get();
    }

    @Override
    public long nextFilePosition(final long position) {
        assert position >= 0;
        validateNotClosed(this);
        final int fileIndex = positionToFileIndex(position);
        final boolean open = fileIndex < fileMappers.size() && fileMappers.get(fileIndex) != null;
        return open || getOrCreateFile(fileIndex).exists() ? (position & ~positionInFileMask) + maxFileSize
                : NULL_POSITION;
    }

    private void closeFilesIfNecessary() {
        while (openFiles > maxOpenFiles) {
            final int lruIndex = lruFileIndex();
            if (lruIndex >= 0) {
                close(lruIndex);
            }
        }
    }

    @Override
    public boolean isClosed() {
        return closed.getAcquire();
    }

    private void close(final int fileIndex) {
        final FileMapper fileMapper = fileMappers.set(fileIndex, null);
        if (fileMapper != null) {
            fileMapper.close();
            openFiles--;
        }
        files.set(fileIndex, null);
        timeStamps[fileIndex] = 0;
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            try {
                for (int fileIndex = 0; fileIndex < fileMappers.size(); fileIndex++) {
                    close(fileIndex);
                }
                streamSyncCount.close();
            } finally {
                lifecycleListener.onClosed(this);
            }
        }
    }

    @Override
    public StringBuilder describeTo(final StringBuilder sb) {
        return sb.append("RollingFileMapper")
                .append(":baseFile=").append(baseFile.getPath())
                .append("|accessMode=").append(accessMode)
                .append("|maxFileSize=").append(maxFileSize)
                .append("|regionSize=").append(regionSize)
                .append("|overlapSize=").append(overlapSize)
                .append("|filesToCreateAhead=").append(filesToCreateAhead)
                .append("|maxOpenFiles=").append(maxOpenFiles)
                .append("|openFiles=").append(openFiles)
                .append("|closed=").append(isClosed());
    }

    @Override
    public String toString() {
        return Describable.describe(this);
    }
}
