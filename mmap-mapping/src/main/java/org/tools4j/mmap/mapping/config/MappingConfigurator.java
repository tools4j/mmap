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
import org.tools4j.mmap.core.config.CoreConfigurations;
import org.tools4j.mmap.mapping.api.DynamicMapping;
import org.tools4j.mmap.mapping.api.FileInitialiser;
import org.tools4j.mmap.mapping.api.Mappings;
import org.tools4j.mmap.mapping.impl.MappingConfiguratorImpl;

import java.util.function.Consumer;

/**
 * Configurator to build a {@link MappingConfig} used to create {@link DynamicMapping dynamic mappings} from files
 * through {@link Mappings}.
 */
public interface MappingConfigurator extends MappingConfig {
    /**
     * Sets the minimum size (and incremental size) of the file, applicable only if
     * {@linkplain #expandFile() expand-file} mode is in use. The minimum file size must be a multiple of the
     * {@linkplain #regionSize() region size}, or zero in which case the file is expanded in region-size increments.
     *
     * @param minFileSize the minimum file size in bytes, also used as minimum file size increments; minimum size zero
     *                    implies region-sized increments
     * @return this configurator for method chaining
     * @throws IllegalArgumentException if min file size is neither zero nor a power of two and a multiple of the OS
     *                                  page size
     * @see #expandFile(boolean)
     * @see #maxFileSize(long)
     */
    MappingConfigurator minFileSize(long minFileSize);

    /**
     * Sets the maximum size of a file newly created when mapped. The maximum file size must be a multiple of the
     * {@linkplain #regionSize() region size}. If {@linkplain #expandFile() expand-file} mode is in use, the maximum
     * file size must also be a multiple of {@link #minFileSize() minimum file size} unless that is set to zero (which
     * implies region-sized increments).
     *
     * @param maxFileSize the maximum file size in bytes
     * @return this configurator for method chaining
     * @throws IllegalArgumentException if max file size is not a power of two or not a multiple of the OS page size
     * @see #minFileSize(long)
     * @see #expandFile(boolean)
     */
    MappingConfigurator maxFileSize(long maxFileSize);

    /**
     * Sets the size of the region mapped into memory when an actual mapping operation occurs. Region sizes must be a
     * power of two and a multiple of the OS dependant
     * {@linkplain org.tools4j.mmap.mapping.impl.Constants#REGION_SIZE_GRANULARITY page size}.
     * Typical OS page sizes are 4K (x86, ARM), 16K (Mac M1, ARM64) or 64K, and typical region sizes are between 4K
     * and 4M.
     *
     * @param regionSize the region size in bytes
     * @return this configurator for method chaining
     * @throws IllegalArgumentException if region size is not a power of two or not a multiple of the OS page size
     */
    MappingConfigurator regionSize(int regionSize);

    /**
     * Sets the overlap size, the number of bytes mapped beyond the end of every region, see
     * {@link MappingConfig#overlapSize()}. The overlap size must be a multiple of the OS dependant
     * {@linkplain org.tools4j.mmap.mapping.impl.Constants#REGION_SIZE_GRANULARITY page size}, and no more than the
     * {@linkplain #regionSize() region size}, which is validated when the configuration is used;
     * {@link MappingConfig#OVERLAP_SIZE_AUTO} chooses it for the file when a mapping is created.
     *
     * @param overlapSize the overlap size in bytes, zero for no overlap, or {@link MappingConfig#OVERLAP_SIZE_AUTO}
     * @return this configurator for method chaining
     * @throws IllegalArgumentException if overlap size is neither {@link MappingConfig#OVERLAP_SIZE_AUTO} nor a
     *                                  non-negative multiple of the OS page size
     */
    MappingConfigurator overlapSize(int overlapSize);

    /**
     * Sets the expand-file option, true if files should be expanded as needed, and false to create the full-size file
     * on initiation.
     * @param expandFile true if files should be expanded as needed, and false to create the max-size file on initiation
     * @return this configurator for method chaining
     * @see #minFileSize(long)
     * @see #maxFileSize(long)
     */
    MappingConfigurator expandFile(boolean expandFile);

    /**
     * Sets the roll-files option, true if files should be indexed and rolled when they reach the
     * {@linkplain #maxFileSize() maximum file size}.
     *
     * @param rollFiles true if files should be rolled when the maximum file size is reached
     * @return this configurator for method chaining
     * @see #maxFileSize(long)
     * @see #maxOpenFiles(int)
     */
    MappingConfigurator rollFiles(boolean rollFiles);

    /**
     * Sets the maximum number of open files, applicable only if {@linkplain #rollFiles() file rolling} is used.
     *
     * @param maxOpenFiles the maximum files to keep open in file rolling mode, or zero to reset it to the default
     * @return this configurator for method chaining
     * @throws IllegalArgumentException if max open files is negative
     * @see #rollFiles(boolean)
     */
    MappingConfigurator maxOpenFiles(int maxOpenFiles);

    /**
     * Sets the number of files to create ahead if file rolling is used, that is, before they are actually used for
     * mappings.
     *
     * @param filesToCreateAhead the number of files to create ahead, zero to disable or a positive number to enable
     * @return this configurator for method chaining
     * @throws IllegalArgumentException if files to create ahead is negative
     * @see #rollFiles(boolean)
     */
    MappingConfigurator filesToCreateAhead(int filesToCreateAhead);

    /**
     * Sets the file initialiser, providing the hook invoked before a file or its new space is accessed through a
     * mapping.
     *
     * @param fileInitialiser the file initialiser, for instance {@link FileInitialiser#ZERO}
     * @return this configurator for method chaining
     * @see MappingConfigurations#defaultFileInitialiser()
     */
    MappingConfigurator fileInitialiser(FileInitialiser fileInitialiser);

    /**
     * Sets the mapping strategy configuration to use. Alternatively, {@link #mappingStrategy(Consumer)} can be used
     * to customize the mapping strategy in place.
     *
     * @param config the mapping strategy configuration
     * @return this configurator for method chaining
     */
    MappingConfigurator mappingStrategy(MappingStrategyConfig config);

    /**
     * Configures the mapping strategy to use, usually provided in lambda-format:
     * <pre><code>
     * mappingConfig.mappingStrategy(cfg -&gt; cfg.cacheSize(16).asyncMapping(true));
     * </code></pre>
     * The configurator passed to the consumer starts from the current mapping strategy of this configurator, that is,
     * the one set previously or otherwise the one of the defaults this configurator was created with.
     *
     * @param configurator a consumer for the configurator to customize strategy configuration
     * @return this configurator for method chaining
     */
    MappingConfigurator mappingStrategy(Consumer<? super MappingStrategyConfigurator> configurator);

    /**
     * Sets the listener for lifecycle events such as files created, opened and closed.
     *
     * @param lifecycleListener the lifecycle listener, for instance {@link LifecycleListener#NO_OP}
     * @return this configurator for method chaining
     * @see MappingConfigurations#defaultLifecycleListener()
     */
    MappingConfigurator lifecycleListener(LifecycleListener lifecycleListener);

    /**
     * Sets the listener for errors that cannot be thrown to the caller, and for warnings.
     *
     * @param errorListener the error listener, for instance {@link ErrorListener#NO_OP}
     * @return this configurator for method chaining
     * @see CoreConfigurations#defaultErrorListener()
     */
    MappingConfigurator errorListener(ErrorListener errorListener);

    /**
     * Resets all values set on this configurator, so that values are again taken from the defaults this configurator
     * was created with.
     *
     * @return this configurator for method chaining
     */
    MappingConfigurator reset();

    /**
     * Creates and returns a new configurator instance that allows customization of mapping configuration. System
     * defaults are used where no custom configuration is provided.
     *
     * @return a new mapping configurator
     * @see MappingConfig#getDefault()
     */
    static MappingConfigurator configure() {
        return new MappingConfiguratorImpl();
    }

    /**
     * Creates and returns a new configurator instance that allows customization of mapping configuration. The provided
     * default configuration values are used where no custom configuration is provided.
     *
     * @param defaults the default configuration values to use if no custom override is made
     * @return a new mapping configurator
     */
    static MappingConfigurator configure(final MappingConfig defaults) {
        return new MappingConfiguratorImpl(defaults);
    }
}
