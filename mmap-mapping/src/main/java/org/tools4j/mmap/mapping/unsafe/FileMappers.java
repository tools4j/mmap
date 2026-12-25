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

import org.tools4j.mmap.core.internal.FileStores;
import org.tools4j.mmap.core.unsafe.Unsafe;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.config.MappingConfig;
import org.tools4j.mmap.mapping.config.MappingConfigurations;
import org.tools4j.mmap.mapping.impl.MappingConfigImpl;
import org.tools4j.mmap.mapping.impl.MappingValidations;

import java.io.File;
import java.io.UncheckedIOException;

import static java.util.Objects.requireNonNull;

@Unsafe
public enum FileMappers {
    ;
    public static FileMapper create(final File file,
                                    final AccessMode accessMode,
                                    final MappingConfig mappingConfig) {
        final MappingConfig config = resolveOverlapSize(file, mappingConfig);
        switch (accessMode) {
            case READ_ONLY:
                if (config.rollFiles()) {
                    return isAsyncMapping(config)
                            ? ConcurrentRollingFileMapper.forReadOnly(file, config)
                            : RollingFileMapper.forReadOnly(file, config);
                }
                return new ReadOnlyFileMapper(file, config.fileInitialiser(), config.lifecycleListener(),
                        config.errorListener());
            case READ_WRITE:
                MappingValidations.validateHugePageSizes(config, FileStores.hugePageSize(file), file);
                if (config.rollFiles()) {
                    return isAsyncMapping(config)
                            ? ConcurrentRollingFileMapper.forReadWrite(file, accessMode, config)
                            : RollingFileMapper.forReadWrite(file, accessMode, config);
                }
                if (config.expandFile()) {
                    return new ExpandableSizeFileMapper(file, config.minFileSize(), config.maxFileSize(),
                            config.regionSize(), config.overlapSize(), config.fileInitialiser(),
                            config.lifecycleListener(), config.errorListener());
                }
                return new FixedSizeFileMapper(file, config.maxFileSize() + config.overlapSize(), accessMode,
                        config.fileInitialiser(), config.lifecycleListener(), config.errorListener());
            default:
                throw new IllegalArgumentException("Unsupported access mode: " + accessMode);
        }
    }

    /**
     * Returns the given config if its overlap size is set, and otherwise a copy with the overlap size chosen for the
     * file: 0 on {@code hugetlbfs}, else the {@linkplain MappingConfigurations#defaultOverlapSize() default}.
     *
     * @param file   the file, or base file of rolling files, which may not exist yet, nor its directory
     * @param config the mapping config, with overlap size {@link MappingConfig#OVERLAP_SIZE_AUTO} or set
     * @return the config with an overlap size other than {@link MappingConfig#OVERLAP_SIZE_AUTO}
     * @throws IllegalArgumentException if the overlap size chosen is greater than the region size
     * @throws UncheckedIOException     if the file system of the file cannot be determined
     */
    public static MappingConfig resolveOverlapSize(final File file, final MappingConfig config) {
        if (config.overlapSize() != MappingConfig.OVERLAP_SIZE_AUTO) {
            return config;
        }
        final int overlapSize = resolveOverlapSizeAuto(file, config.regionSize());
        return new MappingConfigImpl(
                config.minFileSize(), config.maxFileSize(), config.regionSize(), overlapSize, config.expandFile(),
                config.rollFiles(), config.maxOpenFiles(), config.filesToCreateAhead(), config.fileInitialiser(),
                config.mappingStrategy().toImmutableConfig(), config.lifecycleListener(), config.errorListener()
        );
    }

    /**
     * Returns the overlap size chosen for a file whose mapping config has overlap size
     * {@link MappingConfig#OVERLAP_SIZE_AUTO}: 0 on {@code hugetlbfs}, else the
     * {@linkplain MappingConfigurations#defaultOverlapSize() default}.
     *
     * @param file       the file, or base file of rolling files, which may not exist yet, nor its directory
     * @param regionSize the region size of the mapping config
     * @return the overlap size chosen, at most the region size
     * @throws IllegalArgumentException if the default overlap size is greater than the region size
     * @throws UncheckedIOException     if the file system of the file cannot be determined
     */
    public static int resolveOverlapSizeAuto(final File file, final int regionSize) {
        if (FileStores.hugePageSize(file) != 0) {
            return 0;
        }
        final int overlapSize = MappingConfigurations.defaultOverlapSize();
        if (overlapSize <= regionSize) {
            return overlapSize;
        }
        throw new IllegalArgumentException("Overlap size " + overlapSize + " for file " + file.getAbsolutePath() +
                " is greater than the region size " + regionSize + ", chosen as it is not configured; " +
                "configure one, or set " + MappingConfigurations.OVERLAP_SIZE_PROPERTY +
                " for all mappings not configuring one, to at most " + regionSize);
    }

    /**
     * Async mapping maps from a second thread, which requires a thread-safe rolling file mapper; async unmapping does
     * not, as unmapping is thread-safe for all file mappers.
     */
    private static boolean isAsyncMapping(final MappingConfig config) {
        return config.mappingStrategy().asyncMapping().isPresent();
    }

    /**
     * Returns a file mapper over the same file(s) as the given one, for use by one other thread such as an async
     * mapping thread. For a {@link ConcurrentRollingFileMapper}, this is a new per-thread file mapper;
     * all other file mappers except for {@link RollingFileMapper} are thread-safe, and the given file mapper itself is
     * returned.
     * <p>
     * The returned file mapper must not be closed by the caller, it is released when the given file mapper is closed,
     * which must happen only after the other thread has stopped using it.
     *
     * @param fileMapper the file mapper whose file(s) are to be mapped by another thread
     * @return a file mapper for use by the other thread
     * @throws IllegalArgumentException if the given file mapper is single-threaded
     */
    public static FileMapper forThread(final FileMapper fileMapper) {
        if (fileMapper instanceof ConcurrentRollingFileMapper.PerThreadFileMapper perThreadFileMapper) {
            return perThreadFileMapper.newSibling();
        }
        if (fileMapper instanceof RollingFileMapper) {
            throw new IllegalArgumentException("Single-threaded " + fileMapper + " cannot be used by another thread");
        }
        return requireNonNull(fileMapper);
    }
}
