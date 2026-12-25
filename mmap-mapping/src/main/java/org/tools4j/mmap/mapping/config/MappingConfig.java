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
package org.tools4j.mmap.mapping.config;

import org.tools4j.mmap.core.base.ErrorListener;
import org.tools4j.mmap.core.base.LifecycleListener;
import org.tools4j.mmap.mapping.api.DynamicMapping;
import org.tools4j.mmap.mapping.api.FileInitialiser;
import org.tools4j.mmap.mapping.api.Mappings;

import static org.tools4j.mmap.mapping.impl.MappingConfigDefaults.MAPPING_CONFIG_DEFAULTS;

/**
 * Configuration used to create {@link DynamicMapping dynamic mappings} from files through {@link Mappings}.
 */
public interface MappingConfig {
    /**
     * The {@linkplain #overlapSize() overlap size} of a configuration that does not set it: chosen for the file when a
     * mapping is created, 0 on {@code hugetlbfs} and {@link MappingConfigurations#defaultOverlapSize()} elsewhere,
     * 64 KB unless system property {@value MappingConfigurations#OVERLAP_SIZE_PROPERTY} is set.
     */
    int OVERLAP_SIZE_AUTO = -1;

    /**
     * Returns the minimum size (and size increment) of a file when {@link #expandFile() expand-file} mode is in use.
     *
     * @return the minimum size (and size increment) of file when {@link #expandFile() expand-file} mode is in use
     */
    long minFileSize();

    /**
     * Returns the maximum file size, the size of the data a file holds: positions from zero up to the max file size.
     * Files are created with this size unless {@linkplain #expandFile() expand-file} mode is in use, in which case
     * files grow up to this size. If {@linkplain #rollFiles() file rolling} is used, this is the size of every
     * individual file, and the next file is used for positions beyond.
     * <p>
     * Files are physically larger than this by the {@linkplain #overlapSize() overlap size}, so that the last region
     * of a file can be mapped with its overlap as well. These extra bytes are only accessible through the overlap of
     * the last region; with file rolling, they are not the first bytes of the next file.
     *
     * @return the maximum file size in bytes, a power of two and a multiple of the region size, not including the
     *         overlap size
     */
    long maxFileSize();

    /**
     * Returns the size of the region mapped into memory when an actual mapping operation occurs.
     *
     * @return the region size in bytes, a power of two and a multiple of the OS page size
     */
    int regionSize();

    /**
     * Returns the overlap size, the number of bytes mapped beyond the end of every region, so that at least this many
     * contiguous bytes are accessible from any position through the mapping of the region the position lies in. This
     * includes the last region of a file, whose overlap lies beyond the {@linkplain #maxFileSize() max file size}:
     * files are physically larger than their max size by the overlap size, also with
     * {@linkplain #rollFiles() file rolling}, where the overlap of a file's last region is not continued in the next
     * file: data written there is only accessible through the last region of the file.
     * <p>
     * A file must be read with an overlap size no larger than the one it was written with. A read-only mapping of a
     * region is only available once the file covers the region plus its overlap: with a larger overlap than the
     * writer's, the last region of a file never becomes available, as the file does not grow beyond the writer's
     * overlap. A smaller overlap is fine, but limits the contiguous bytes accessible to the reader's overlap. A
     * writable mapping with a larger overlap than the file was created with grows the file by the difference.
     * <p>
     * Unless set explicitly, the overlap size is {@link #OVERLAP_SIZE_AUTO}, chosen for the file when a mapping is
     * created; creating a mapping fails if the overlap size is greater than the {@linkplain #regionSize() region size},
     * or on {@code hugetlbfs} not 0 or a multiple of the huge page size.
     *
     * @return the overlap size in bytes, between zero and region size, and a multiple of the OS page size, or
     *         {@link #OVERLAP_SIZE_AUTO} to choose it for the file
     * @see org.tools4j.mmap.mapping.api.RegionMetrics#overlapSize()
     */
    int overlapSize();

    /**
     * Returns whether files should be expanded as needed, or created at maximum size upfront.
     *
     * @return true if files should be expanded as needed, and false to create the max-size file on initiation
     */
    boolean expandFile();

    /**
     * Returns whether files should be rolled (with indexation) when the maximum file size is reached.
     *
     * @return true if files should be rolled (with indexation) when the {@linkplain #maxFileSize() maximum file size}
     *         is reached
     */
    boolean rollFiles();

    /**
     * Returns the maximum number of files kept open at once if file rolling is used; files are closed on a
     * least-recently-used basis. The value must be no less than the number of threads mapping files, that is, one
     * plus one each for async mapping and async unmapping if used.
     *
     * @return the maximum files kept open if {@linkplain #rollFiles() file rolling} is used
     */
    int maxOpenFiles();

    /**
     * Returns the number of files to create ahead if file rolling is used, that is, before they are actually used
     * for mappings.
     *
     * @return the number of files to create ahead if {@linkplain #rollFiles() file rolling} is used, zero if none
     */
    int filesToCreateAhead();

    /**
     * Returns the file initialiser, providing the hook invoked before a file or its new space is accessed through a
     * mapping, for instance {@link FileInitialiser#LAZY} leaving new file space sparse, or {@link FileInitialiser#ZERO}
     * allocating it by writing zero bytes.
     *
     * @return the file initialiser
     * @see MappingConfigurations#defaultFileInitialiser()
     */
    FileInitialiser fileInitialiser();

    /**
     * Returns the mapping strategy to use.
     *
     * @return the mapping strategy to use
     */
    MappingStrategyConfig mappingStrategy();

    /**
     * Returns the listener for lifecycle events such as files created, opened and closed.
     *
     * @return the lifecycle listener
     */
    LifecycleListener lifecycleListener();

    /**
     * Returns the listener for errors that cannot be thrown to the caller, and for warnings.
     *
     * @return the error listener
     */
    ErrorListener errorListener();

    /**
     * Returns an immutable version of this mapping config.
     *
     * @return an immutable version of this mapping config, for instance useful if this is a {@link MappingConfigurator}
     */
    MappingConfig toImmutableConfig();

    /**
     * Creates and returns a new configurator instance that allows customization of mapping configuration. System
     * defaults are used where no custom configuration is provided.
     *
     * @return a new mapping configurator
     * @see #getDefault()
     */
    static MappingConfigurator configure() {
        return MappingConfigurator.configure();
    }

    /**
     * Creates and returns a new configurator instance that allows customization of mapping configuration. The provided
     * default configuration values are used where no custom configuration is provided.
     *
     * @param defaults the default configuration values to use if no custom override is made
     * @return a new mapping configurator
     */
    static MappingConfigurator configure(final MappingConfig defaults) {
        return MappingConfigurator.configure(defaults);
    }

    /**
     * Returns the mapping config system defaults.
     * @return the default mapping config
     * @see org.tools4j.mmap.mapping.impl.MappingConfigDefaults
     */
    static MappingConfig getDefault() {
        return MAPPING_CONFIG_DEFAULTS;
    }
}
