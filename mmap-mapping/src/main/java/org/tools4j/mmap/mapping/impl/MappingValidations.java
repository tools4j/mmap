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
package org.tools4j.mmap.mapping.impl;

import org.tools4j.mmap.mapping.config.MappingConfig;

import java.io.File;

import static org.tools4j.mmap.core.internal.PowersOfTwo.isPowerOfTwo;
import static org.tools4j.mmap.core.internal.Validations.validateGreaterThanZero;
import static org.tools4j.mmap.core.internal.Validations.validateNonNegative;
import static org.tools4j.mmap.core.internal.Validations.validatePowerOfTwo;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_ADDRESS;
import static org.tools4j.mmap.mapping.impl.Constants.REGION_SIZE_GRANULARITY;

public enum MappingValidations {
    ;

    /**
     * Validates the sizes of a mapping config for a writable file on {@code hugetlbfs}, whose mappings and file
     * lengths must be multiples of its huge page size.
     *
     * @param config       the mapping config of the file
     * @param hugePageSize the huge page size of the file system of the file, 0 if not on {@code hugetlbfs}, which
     *                     validates nothing
     * @param file         the file, or base file of rolling files
     * @throws IllegalArgumentException if a size is not a multiple of the huge page size
     */
    public static void validateHugePageSizes(final MappingConfig config, final long hugePageSize, final File file) {
        validateHugePageMultiple("Region size", config.regionSize(), hugePageSize, file);
        validateHugePageMultiple("Overlap size", config.overlapSize(), hugePageSize, file);
        validateHugePageMultiple("Min file size", config.minFileSize(), hugePageSize, file);
        validateHugePageMultiple("Max file size", config.maxFileSize(), hugePageSize, file);
    }

    /**
     * Validates that a size of a file on {@code hugetlbfs} is a multiple of its huge page size.
     *
     * @param name         the name of the size in the message, for instance {@code Region size}
     * @param size         the size, zero being a multiple
     * @param hugePageSize the huge page size, 0 if not on {@code hugetlbfs}, which validates nothing
     * @param file         the file, for the message
     * @throws IllegalArgumentException if the size is not a multiple of the huge page size
     */
    public static void validateHugePageMultiple(final String name,
                                                final long size,
                                                final long hugePageSize,
                                                final File file) {
        if (hugePageSize > 0 && size % hugePageSize != 0) {
            throw new IllegalArgumentException(name + " " + size + " is not a multiple of the huge page size " +
                    hugePageSize + " of hugetlbfs: " + file);
        }
    }

    public static void validateAddress(final long address) {
        if (address <= NULL_ADDRESS) {
            throw new IllegalArgumentException("Invalid address " + address);
        }
    }

    public static void validatePositionState(final long position) {
        if (position < 0) {
            throw new IllegalStateException("Invalid current position");
        }
    }

    public static void validatePosition(final long position) {
        if (position < 0) {
            throw new IllegalArgumentException("Position cannot be negative, but was " + position);
        }
    }

    public static void validateRegionPosition(final long position, final int regionSize) {
        assert isPowerOfTwo(regionSize);
        if (position < 0 || 0 != (position & (regionSize - 1))) {
            throw new IllegalArgumentException("Invalid region position " + position + " for region size " + regionSize);
        }
    }

    public static void validatePositionDelta(final long position, final long delta) {
        assert position >= 0;
        if (position + delta < 0) {
            throw new IllegalArgumentException("Invalid position delta " + delta + " from start position " + position);
        }
    }

    public static void validateLimit(final long position, final long limit, final int maxLength) {
        if (position > limit || (limit - position) > maxLength) {
            throw new IllegalArgumentException("Invalid limit " + limit + " for position " + position +
                    " and mapping with max length " + maxLength);
        }
    }

    public static void validateFixedMappingLength(final long offset, final long fileSize) {
        if (fileSize - offset > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Mapping length exceeds integer limit for offset " + offset +
                    " and file size " + fileSize);
        }
    }

    /** Validates a requested length, the explicit length argument of a move or the length kept from previous ones */
    public static void validateMappingLength(final long position, final int length, final int maxLength) {
        if (length < 0) {
            throw new IllegalArgumentException("Invalid length " + length +
                    ", must be non-negative or STRETCH_LENGTH (-1)");
        }
        if (length > maxLength) {
            throw new IllegalArgumentException("Requested length " + length + " exceeds max length " + maxLength +
                    " at position " + position);
        }
    }

    public static void validateRegionSize(final int regionSize) {
        if (!isPowerOfTwo(regionSize) || regionSize % REGION_SIZE_GRANULARITY != 0) {
            throw new IllegalArgumentException("Region size must be a power of two and a multiple of " +
                    REGION_SIZE_GRANULARITY + " but was " + regionSize);
        }
    }

    /** Validates a configured overlap size, which may be {@link MappingConfig#OVERLAP_SIZE_AUTO} */
    public static void validateConfiguredOverlapSize(final int overlapSize) {
        if (overlapSize != MappingConfig.OVERLAP_SIZE_AUTO) {
            validateOverlapSize(overlapSize);
        }
    }

    public static void validateOverlapSize(final int overlapSize) {
        if (overlapSize < 0 || overlapSize % REGION_SIZE_GRANULARITY != 0) {
            throw new IllegalArgumentException("Overlap size must be non-negative and a multiple of " +
                    REGION_SIZE_GRANULARITY + " but was " + overlapSize);
        }
    }

    public static void validateAlignment(final int alignment, final int regionSize) {
        if (!isPowerOfTwo(alignment) || alignment > regionSize) {
            throw new IllegalArgumentException("Alignment must be a power of two no greater than region size " +
                    regionSize + " but was " + alignment);
        }
    }

    /** Validates the overlap size relative to the region size, which is expected to be valid */
    public static void validateOverlapSize(final int regionSize, final int overlapSize) {
        if (overlapSize < 0 || overlapSize > regionSize) {
            throw new IllegalArgumentException("Overlap size must be between zero and region size " + regionSize +
                    " but was " + overlapSize);
        }
        if ((long)regionSize + overlapSize > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Region size " + regionSize + " plus overlap size " + overlapSize +
                    " exceeds max mapping size " + Integer.MAX_VALUE);
        }
    }

    public static void validateInitialPoolSize(final int initialPoolSize) {
        validateNonNegative("Initial pool size", initialPoolSize);
    }

    public static void validateMinFileSize(final long minFileSize) {
        if (minFileSize != 0 && (!isPowerOfTwo(minFileSize) || minFileSize % REGION_SIZE_GRANULARITY != 0)) {
            throw new IllegalArgumentException("Min file size must be zero or a power of two and a multiple of " +
                    REGION_SIZE_GRANULARITY + " but was " + minFileSize);
        }
    }

    public static void validateMaxFileSize(final long maxFileSize) {
        if (!isPowerOfTwo(maxFileSize) || maxFileSize % REGION_SIZE_GRANULARITY != 0) {
            throw new IllegalArgumentException("Max file size must be a power of two and a multiple of " +
                    REGION_SIZE_GRANULARITY + " but was " + maxFileSize);
        }
    }

    /**
     * Validates file sizes relative to each other and to region size; all sizes are expected to be valid individually,
     * hence powers of two, so that "at least" implies "a multiple of".
     */
    public static void validateFileSizes(final long minFileSize,
                                         final long maxFileSize,
                                         final boolean expandFile,
                                         final int regionSize) {
        if (maxFileSize < regionSize) {
            throw new IllegalArgumentException("Max file size " + maxFileSize +
                    " must be a multiple of region size " + regionSize);
        }
        if (expandFile && minFileSize != 0) {
            if (minFileSize < regionSize) {
                throw new IllegalArgumentException("Min file size " + minFileSize +
                        " must be zero or a multiple of region size " + regionSize);
            }
            if (minFileSize > maxFileSize) {
                throw new IllegalArgumentException("Max file size " + maxFileSize +
                        " must be a multiple of min file size " + minFileSize);
            }
        }
    }

    public static void validateFileSizeIncrement(final long fileSizeIncrement) {
        if (!isPowerOfTwo(fileSizeIncrement) || fileSizeIncrement % REGION_SIZE_GRANULARITY != 0) {
            throw new IllegalArgumentException("File size increment must be a power of two and a multiple of " +
                    REGION_SIZE_GRANULARITY + " but was " + fileSizeIncrement);
        }
    }

    public static void validateMaxOpenFiles(final int maxOpenFiles) {
        if (maxOpenFiles <= 0) {
            throw new IllegalArgumentException("Max open files must be at least one but was " +  maxOpenFiles);
        }
    }

    public static void validateRegionCacheSize(final int cacheSize) {
        validatePowerOfTwo("Region cache size", cacheSize);
    }

    public static void validateRegionLruCacheSize(final int cacheSize) {
        validateNonNegative("Region LRU cache size", cacheSize);
    }

    public static void validateRegionsToMapAhead(final int regionsToMapAhead) {
        validateGreaterThanZero("Regions to map ahead", regionsToMapAhead);
    }

    public static void validateAheadMappingCacheSize(final int aheadMappingCacheSize) {
        validateNonNegative("Ahead-mapping cache size", aheadMappingCacheSize);
        if (aheadMappingCacheSize > 0) {
            validatePowerOfTwo("Ahead-mapping cache size", aheadMappingCacheSize);
        }
    }

    public static void validateUnmappingCacheSize(final int cacheSize) {
        validatePowerOfTwo("Unmapping cache size", cacheSize);
    }

    public static void validateCloseTimeout(final long closeTimeoutNanos) {
        if (closeTimeoutNanos <= 0) {
            throw new IllegalArgumentException("Close timeout must be positive but was " + closeTimeoutNanos +
                    " nanoseconds");
        }
    }

    public static void validateFilesToCreateAhead(final int filesToCreateAhead) {
        validateNonNegative("Files to create ahead", filesToCreateAhead);
    }

    public static void validateTouchAheadLead(final long leadNanos) {
        validateNonNegative("Touch-ahead lead time", leadNanos);
    }

    public static void validateTouchAheadMin(final int minDistance) {
        validateNonNegative("Touch-ahead min distance", minDistance);
    }

    public static void validateTouchAheadMax(final int maxDistance) {
        validateNonNegative("Touch-ahead max distance", maxDistance);
    }

    public static void validateTouchAheadChunk(final int chunk) {
        validateNonNegative("Touch-ahead chunk", chunk);
    }

}
