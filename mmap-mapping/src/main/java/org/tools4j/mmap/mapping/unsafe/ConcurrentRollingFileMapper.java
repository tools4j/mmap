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

import org.tools4j.mmap.core.base.Describable;
import org.tools4j.mmap.core.base.ErrorListener;
import org.tools4j.mmap.core.base.LifecycleListener;
import org.tools4j.mmap.core.concurrent.AtomicArray;
import org.tools4j.mmap.core.config.CoreConfigurations;
import org.tools4j.mmap.core.unsafe.FileMappings;
import org.tools4j.mmap.core.unsafe.Unsafe;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.FileInitialiser;
import org.tools4j.mmap.mapping.config.MappingConfig;
import org.tools4j.mmap.mapping.config.MappingConfigurations;
import org.tools4j.mmap.mapping.impl.ConcurrentLruCache;
import org.tools4j.mmap.mapping.impl.RollingFiles;

import java.io.File;
import java.nio.channels.FileChannel;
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
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateRegionSize;

/**
 * Splits a logical stream across multiple physical files ("rolling"), creating a new file once the current one reaches
 * its maximum size and keeping at most a configured number of files open at a time.
 * <p>
 * Every file has the max file size, and a mapping lies within one file, except for the mirror mapped window of the
 * last region of a file and the first region of the next one, see {@link FileMapper#continuousAcrossFiles()}; mapping
 * it holds both files, so that mirror mapping needs two open files per per-thread file mapper.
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
    /** The owner and the async mapping thread's sibling */
    private static final int MIN_PER_THREAD_FILE_MAPPERS = 2;

    private final File baseFile;
    private final FileMapperFactory fileMapperFactory;
    private final long maxFileSize;
    private final int regionSize;
    private final int filesToCreateAhead;
    private final int maxOpenFiles;
    private final AccessMode accessMode;
    private final StreamSyncCount streamSyncCount;
    private final LifecycleListener lifecycleListener;
    private final ErrorListener errorListener;
    private final MirrorWindowMapper mirrorWindowMapper;
    /**
     * Position of the last region of a file: writers mapping from there with {@link MappingMode#MAP_OR_CREATE} first
     * create the next file up to a region, so that readers mirror mapping the last region find it also if this mapper
     * doesn't mirror map; {@link Long#MAX_VALUE} for read-only mappers and without mirror windows wanted
     */
    private final long nextFilePosition;
    private final long positionInFileMask;
    private final int positionToFileIndexShift;

    private final AtomicArray<File> files;
    private final ConcurrentLruCache<SingleFileMapper> fileMappers;
    private final IntFunction<File> fileFactory = this::fileForIndex;
    private final IntFunction<SingleFileMapper> eagerFileMapperFactory = index -> fileMapperForIndex(index, true);
    private final IntFunction<SingleFileMapper> lazyFileMapperFactory = index -> fileMapperForIndex(index, false);

    private final AtomicBoolean closed = new AtomicBoolean(false);

    private ConcurrentRollingFileMapper(final File baseFile,
                                        final FileMapperFactory fileMapperFactory,
                                        final long maxFileSize,
                                        final int regionSize,
                                        final boolean mirror,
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
        //NOTE: last, as a warning describes this
        this.mirrorWindowMapper = MirrorWindowMapper.createIfEnabled(mirror, baseFile, maxFileSize, regionSize,
                accessMode, this, errorListener);
        if (mirrorWindowMapper != null && maxOpenFiles < 2 * MIN_PER_THREAD_FILE_MAPPERS) {
            throw new IllegalArgumentException(tooFewOpenFilesMessage(maxOpenFiles, MIN_PER_THREAD_FILE_MAPPERS));
        }
        this.nextFilePosition = mirror && accessMode != AccessMode.READ_ONLY ? maxFileSize - regionSize
                : Long.MAX_VALUE;
        lifecycleListener.onOpened(this);
    }

    public static FileMapper forReadOnly(final File baseFile,
                                         final MappingConfig config) {
        return forReadOnly(baseFile, config.maxFileSize(), config.regionSize(), config.overlap(),
                config.maxOpenFiles(), config.fileInitialiser(), config.lifecycleListener(), config.errorListener());
    }

    public static FileMapper forReadOnly(final File baseFile,
                                         final long maxFileSize,
                                         final int regionSize,
                                         final boolean mirror,
                                         final int maxOpenFiles,
                                         final FileInitialiser fileInitialiser) {
        return forReadOnly(baseFile, maxFileSize, regionSize, mirror, maxOpenFiles, fileInitialiser,
                MappingConfigurations.defaultLifecycleListener(), CoreConfigurations.defaultErrorListener());
    }

    /**
     * Creates a read-only concurrent rolling file mapper, returning its owner.
     *
     * @param baseFile          the base file of the rolling files
     * @param maxFileSize       the size of each file
     * @param regionSize        the region size
     * @param mirror            true to mirror map the last region of a file with the next file, as the mirror mapping
     *                          mode and support allow, for regions mapped with overlap; needs a max of at least four
     *                          open files then
     * @param maxOpenFiles      the maximum number of files open at a time
     * @param fileInitialiser   the file initialiser
     * @param lifecycleListener the lifecycle listener
     * @param errorListener     the error listener
     * @return the owner file mapper
     * @throws IllegalArgumentException if an argument is invalid, or too few files may be open for mirror mapping
     */
    public static FileMapper forReadOnly(final File baseFile,
                                         final long maxFileSize,
                                         final int regionSize,
                                         final boolean mirror,
                                         final int maxOpenFiles,
                                         final FileInitialiser fileInitialiser,
                                         final LifecycleListener lifecycleListener,
                                         final ErrorListener errorListener) {
        requireNonNull(fileInitialiser);
        requireNonNull(lifecycleListener);
        requireNonNull(errorListener);
        return new ConcurrentRollingFileMapper(baseFile,
                (file, eager) -> new ReadOnlyFileMapper(file, fileInitialiser, lifecycleListener, errorListener),
                maxFileSize, regionSize, mirror, 0, maxOpenFiles, AccessMode.READ_ONLY, null, lifecycleListener,
                errorListener).newOwnerMapper();
    }

    public static FileMapper forReadWrite(final File baseFile,
                                          final AccessMode accessMode,
                                          final MappingConfig config) {
        return forReadWrite(baseFile, accessMode, config.expandFile(), config.minFileSize(), config.maxFileSize(),
                config.regionSize(), config.overlap(), config.filesToCreateAhead(), config.maxOpenFiles(),
                config.fileInitialiser(), config.lifecycleListener(), config.errorListener());
    }

    public static FileMapper forReadWrite(final File baseFile,
                                          final AccessMode accessMode,
                                          final boolean expandFile,
                                          final long minFileSize,
                                          final long maxFileSize,
                                          final int regionSize,
                                          final boolean mirror,
                                          final int filesToCreateAhead,
                                          final int maxOpenFiles,
                                          final FileInitialiser fileInitialiser) {
        return forReadWrite(baseFile, accessMode, expandFile, minFileSize, maxFileSize, regionSize, mirror,
                filesToCreateAhead, maxOpenFiles, fileInitialiser, MappingConfigurations.defaultLifecycleListener(),
                CoreConfigurations.defaultErrorListener());
    }

    /**
     * Creates a read-write concurrent rolling file mapper, returning its owner.
     *
     * @param baseFile           the base file of the rolling files
     * @param accessMode         the access mode
     * @param expandFile         true for files growing on demand, false for files of the max file size from creation
     * @param minFileSize        the size files grow by
     * @param maxFileSize        the size of each file
     * @param regionSize         the region size
     * @param mirror             true to mirror map the last region of a file with the next file, as the mirror
     *                           mapping mode and support allow, for regions mapped with overlap; needs a max of at
     *                           least four open files then
     * @param filesToCreateAhead the number of files created ahead
     * @param maxOpenFiles       the maximum number of files open at a time
     * @param fileInitialiser    the file initialiser
     * @param lifecycleListener  the lifecycle listener
     * @param errorListener      the error listener
     * @return the owner file mapper
     * @throws IllegalArgumentException if an argument is invalid, or too few files may be open for mirror mapping
     */
    public static FileMapper forReadWrite(final File baseFile,
                                          final AccessMode accessMode,
                                          final boolean expandFile,
                                          final long minFileSize,
                                          final long maxFileSize,
                                          final int regionSize,
                                          final boolean mirror,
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
                        regionSize, fileInitialiser, lifecycleListener, errorListener) :
                (file, eager) -> new FixedSizeFileMapper(file, lockFile, maxFileSize, accessMode,
                        eager, fileInitialiser, lifecycleListener, errorListener);
        return new ConcurrentRollingFileMapper(baseFile, fileMapperFactory, maxFileSize, regionSize, mirror,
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


    private SingleFileMapper fileMapperForIndex(final int index, final boolean eager) {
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

    /** Validates that a mapping lies within one file */
    private void validateWithinFile(final long position, final long length) {
        if (length <= 0 || (position & positionInFileMask) + length > maxFileSize) {
            throw new IllegalArgumentException("Mapping of length " + length + " at position " + position +
                    " exceeds its file of max size " + maxFileSize);
        }
    }

    private int openFiles() {
        return fileMappers.size();
    }

    private String tooFewOpenFilesMessage(final int openFiles, final int perThreadFileMappers) {
        return "Mirror mapping " + baseFile + " with async mapping needs at least " + 2 * perThreadFileMappers +
                " open files, as each of " + perThreadFileMappers + " threads mapping it holds two files while " +
                "mapping the last region of a file together with the next file, but maxOpenFiles is " + openFiles +
                ": set maxOpenFiles to " + 2 * perThreadFileMappers + " or more (MappingConfigurator.maxOpenFiles(..)" +
                " or system property " + MappingConfigurations.MAX_OPEN_FILES_PROPERTY + "), or turn mirror " +
                "mapping off with system property " + MappingConfigurations.MIRROR_MAPPING_PROPERTY + "=OFF";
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
                .append("|mirrorMapping=").append(mirrorWindowMapper != null)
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
        private final ConcurrentLruCache.Borrower<SingleFileMapper> borrower;
        /** The borrower holding the next file while mapping a mirror window, null without mirror mapping */
        private final ConcurrentLruCache.Borrower<SingleFileMapper> nextBorrower;
        /** This thread's mirror window mapper, null without mirror mapping */
        private final MirrorWindowMapper windowMapper;
        private final boolean owner;

        private PerThreadFileMapper(final boolean owner) {
            this.borrower = newBorrower(null);
            this.nextBorrower = mirrorWindowMapper == null ? null : newBorrower(borrower);
            this.windowMapper = mirrorWindowMapper == null ? null : mirrorWindowMapper.copy();
            this.owner = owner;
        }

        /**
         * Returns a new borrower, closing the one already held if there is none left; with mirror mapping failing with
         * the max open files needed, as every per-thread file mapper has two borrowers then
         */
        private ConcurrentLruCache.Borrower<SingleFileMapper> newBorrower(
                final ConcurrentLruCache.Borrower<SingleFileMapper> held) {
            try {
                return fileMappers.newBorrower();
            } catch (final IllegalStateException e) {
                if (held != null) {
                    held.close();
                }
                if (mirrorWindowMapper == null) {
                    throw e;
                }
                throw new IllegalStateException(tooFewOpenFilesMessage(maxOpenFiles, maxOpenFiles / 2 + 1), e);
            }
        }

        /**
         * Returns a new per-thread file mapper for use by another thread, released when the owner is closed.
         * @throws IllegalStateException if too few files may be open for another thread mirror mapping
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
        public boolean continuousAcrossFiles() {
            return mirrorWindowMapper != null;
        }

        @Override
        public long map(final long position, final long length, final MappingMode mode) {
            if (position < 0) {
                return NULL_ADDRESS;
            }
            final long positionInFile = position & positionInFileMask;
            final boolean mirrorWindow = isMirrorWindow(positionInFile, length);
            if (!mirrorWindow) {
                validateWithinFile(position, length);
            }
            validateNotClosed(this);
            final int fileIndex = positionToFileIndex(position);
            if (!mirrorWindow && mode == MappingMode.MAP_OR_CREATE && positionInFile >= nextFilePosition) {
                createNextFile(fileIndex + 1);
            }
            final SingleFileMapper mapperForIndex = acquire(borrower, fileIndex, mode);
            if (mapperForIndex == null) {
                return NULL_ADDRESS;
            }
            try {
                return mirrorWindow ? mapMirrorWindow(mapperForIndex, fileIndex, mode)
                        : mapperForIndex.map(positionInFile, length, mode);
            } finally {
                borrower.release();
            }
        }

        /**
         * Creates the file with the given index up to a region, if it doesn't exist or is shorter, releasing it again,
         * so that no second file is held
         */
        private void createNextFile(final int fileIndex) {
            final SingleFileMapper next = acquire(borrower, fileIndex, MappingMode.MAP_OR_CREATE);
            assert next != null : "writers get file mappers";
            try {
                next.channel(0, regionSize, MappingMode.MAP_OR_CREATE);
            } finally {
                borrower.release();
            }
        }

        /** Maps the last region of a file held by the borrower with the next file, held by the next borrower */
        private long mapMirrorWindow(final SingleFileMapper last, final int fileIndex, final MappingMode mode) {
            final FileChannel lastChannel = last.channel(mirrorWindowMapper.lastRegionPosition(), regionSize, mode);
            if (lastChannel == null) {
                return NULL_ADDRESS;
            }
            final SingleFileMapper next = acquire(nextBorrower, fileIndex + 1, mode);
            if (next == null) {
                return NULL_ADDRESS;
            }
            try {
                final FileChannel nextChannel = next.channel(0, regionSize, mode);
                return nextChannel == null ? NULL_ADDRESS : windowMapper.map(lastChannel, nextChannel);
            } finally {
                nextBorrower.release();
            }
        }

        /**
         * Acquires the file mapper of the file with the given index through the given borrower, opening it and creating
         * files ahead as the mode allows, or returns null if the file is not available yet
         */
        private SingleFileMapper acquire(final ConcurrentLruCache.Borrower<SingleFileMapper> by,
                                         final int fileIndex,
                                         final MappingMode mode) {
            final SingleFileMapper mapperForIndex = by.tryAcquire(fileIndex);
            if (mapperForIndex != null) {
                return mapperForIndex;
            }
            //NOTE: read-only mappers never create files, read-write ones not when mapping only if the region exists
            final boolean ifExists = mode == MappingMode.MAP_IF_EXISTS && accessMode != AccessMode.READ_ONLY;
            if ((ifExists || accessMode == AccessMode.READ_ONLY) && !getOrCreateFile(fileIndex).exists()) {
                return null;
            }
            //NOTE: pre-create next files first, furthest first, before acquiring fileIndex itself: this way
            //      fileIndex is never exposed to eviction while its own pre-create batch runs, and the nearest
            //      (soonest-needed) pre-created file ends up most-recently-used, i.e. least likely to be
            //      evicted under pressure
            for (int i = ifExists ? 0 : filesToCreateAhead; i >= 1; i--) {
                by.createIfAbsent(fileIndex + i, eagerFileMapperFactory);
            }
            return by.acquire(fileIndex, ifExists ? lazyFileMapperFactory : eagerFileMapperFactory);
        }

        private boolean isMirrorWindow(final long positionInFile, final long length) {
            return mirrorWindowMapper != null && mirrorWindowMapper.isWindow(positionInFile, length);
        }

        @Override
        public void unmap(final long position, final long address, final long length) {
            assert address > NULL_ADDRESS;
            assert position > NULL_POSITION;
            final boolean mirrorWindow = isMirrorWindow(position & positionInFileMask, length);
            if (!mirrorWindow) {
                validateWithinFile(position, length);
            }
            if (closed.getAcquire()) {
                throw alreadyClosedException(this);
            }
            //NOTE: unmapping needs no file mapper, the mapping outlives the file if it was evicted meanwhile; hence
            //      also thread-safe, e.g. for async unmapping via the owner
            if (mirrorWindow) {
                mirrorWindowMapper.unmap(address);
            } else {
                FileMappings.unmap(address, length);
            }
        }

        @Override
        public void sync(final long position, final long address, final int offset, final int length) {
            assert position >= 0;
            validateNotClosed(this);
            if (accessMode == AccessMode.READ_ONLY) {
                return;
            }
            final long positionInFile = position & positionInFileMask;
            final int fileIndex = positionToFileIndex(position);
            final long inFile = maxFileSize - positionInFile;
            if (offset + (long) length <= inFile) {
                syncFile(fileIndex, positionInFile, address, offset, length);
                return;
            }
            //NOTE: a mirror window, continuing in the next file
            assert mirrorWindowMapper != null;
            if (offset < inFile) {
                syncFile(fileIndex, positionInFile, address, offset, (int) (inFile - offset));
            }
            final int nextOffset = (int) Math.max(0, offset - inFile);
            syncFile(fileIndex + 1, 0, address + inFile, nextOffset, (int) (offset + length - inFile - nextOffset));
        }

        private void syncFile(final int fileIndex, final long positionInFile, final long address, final int offset,
                              final int length) {
            SingleFileMapper mapperForIndex = borrower.tryAcquire(fileIndex);
            if (mapperForIndex == null) {
                //NOTE: the file was evicted after mapping, the mapping outliving it, and is opened again for its
                //      channel, but never created, as it then cannot have been mapped
                final File file = getOrCreateFile(fileIndex);
                if (!file.exists()) {
                    throw new IllegalStateException("File " + file + " of the mapping at position " +
                            positionInFile + " to sync does not exist");
                }
                mapperForIndex = borrower.acquire(fileIndex, lazyFileMapperFactory);
            }
            try {
                mapperForIndex.sync(positionInFile, address, offset, length);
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
                if (nextBorrower != null) {
                    nextBorrower.close();
                }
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
