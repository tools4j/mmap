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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.tools4j.mmap.mapping.config.MappingConfig;

import java.io.File;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_ADDRESS;
import static org.tools4j.mmap.mapping.impl.Constants.REGION_SIZE_GRANULARITY;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateMappingLength;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateAddress;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateAheadMappingCacheSize;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateFileSizeIncrement;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateFilesToCreateAhead;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateFixedMappingLength;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateHugePageSizes;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateInitialPoolSize;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateLimit;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateMaxFileSize;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateMaxOpenFiles;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateMinFileSize;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validatePosition;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validatePositionDelta;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validatePositionState;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateRegionCacheSize;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateRegionLruCacheSize;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateRegionPosition;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateRegionSize;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateRegionsToMapAhead;
import static org.tools4j.mmap.mapping.impl.MappingValidations.validateUnmappingCacheSize;

/**
 * Unit test for the validation methods in {@link MappingValidations}.
 */
class MappingValidationsTest {

    private static final int GRANULARITY = (int) REGION_SIZE_GRANULARITY;
    private static final int REGION_SIZE = 4096;

    private static void valid(final Executable validation) {
        assertDoesNotThrow(validation);
    }

    private static void invalid(final Executable validation) {
        assertThrows(IllegalArgumentException.class, validation);
    }

    @Test
    void addressAndPositionConstraints() {
        valid(() -> validateAddress(NULL_ADDRESS + 1));
        invalid(() -> validateAddress(NULL_ADDRESS));
        valid(() -> validatePositionState(0));
        assertThrows(IllegalStateException.class, () -> validatePositionState(-1));
        valid(() -> validatePosition(0));
        invalid(() -> validatePosition(-1));
    }

    @Test
    void regionPositionConstraints() {
        valid(() -> validateRegionPosition(2L * REGION_SIZE, REGION_SIZE));
        invalid(() -> validateRegionPosition(REGION_SIZE + 1, REGION_SIZE));
        invalid(() -> validateRegionPosition(-REGION_SIZE, REGION_SIZE));
    }

    @Test
    void positionDeltaConstraints() {
        valid(() -> validatePositionDelta(10, -10));
        invalid(() -> validatePositionDelta(10, -11));
    }

    @Test
    void lengthAndLimitConstraints() {
        valid(() -> validateLimit(10, 10, 0));
        valid(() -> validateLimit(10, 20, 10));
        invalid(() -> validateLimit(10, 9, 100));
        invalid(() -> validateLimit(10, 21, 10));
        valid(() -> validateFixedMappingLength(0, Integer.MAX_VALUE));
        valid(() -> validateFixedMappingLength(1, Integer.MAX_VALUE + 1L));
        invalid(() -> validateFixedMappingLength(0, Integer.MAX_VALUE + 1L));
        valid(() -> validateMappingLength(8, 0, 0));
        valid(() -> validateMappingLength(8, 10, 10));
        invalid(() -> validateMappingLength(8, -1, 10));
        invalid(() -> validateMappingLength(8, 11, 10));
    }

    @Test
    void sizesMustBePowersOfTwoAndMultiplesOfGranularity() {
        valid(() -> validateRegionSize(GRANULARITY));
        valid(() -> validateRegionSize(2 * GRANULARITY));
        invalid(() -> validateRegionSize(0));
        invalid(() -> validateRegionSize(3 * GRANULARITY));
        invalid(() -> validateRegionSize(GRANULARITY / 2));

        valid(() -> validateMinFileSize(0));
        valid(() -> validateMinFileSize(GRANULARITY));
        invalid(() -> validateMinFileSize(3L * GRANULARITY));
        invalid(() -> validateMinFileSize(GRANULARITY / 2));

        valid(() -> validateMaxFileSize(GRANULARITY));
        invalid(() -> validateMaxFileSize(0));
        invalid(() -> validateMaxFileSize(3L * GRANULARITY));
        invalid(() -> validateMaxFileSize(GRANULARITY / 2));

        valid(() -> validateFileSizeIncrement(GRANULARITY));
        invalid(() -> validateFileSizeIncrement(3L * GRANULARITY));
        invalid(() -> validateFileSizeIncrement(GRANULARITY / 2));
    }

    @Test
    void countConstraints() {
        valid(() -> validateInitialPoolSize(0));
        invalid(() -> validateInitialPoolSize(-1));
        valid(() -> validateMaxOpenFiles(1));
        invalid(() -> validateMaxOpenFiles(0));
        valid(() -> validateFilesToCreateAhead(0));
        invalid(() -> validateFilesToCreateAhead(-1));
        valid(() -> validateRegionsToMapAhead(1));
        invalid(() -> validateRegionsToMapAhead(0));
    }

    @Test
    void cacheSizeConstraints() {
        valid(() -> validateRegionCacheSize(1));
        valid(() -> validateRegionCacheSize(8));
        invalid(() -> validateRegionCacheSize(0));
        invalid(() -> validateRegionCacheSize(3));
        valid(() -> validateRegionLruCacheSize(0));
        invalid(() -> validateRegionLruCacheSize(-1));
        valid(() -> validateAheadMappingCacheSize(0));
        valid(() -> validateAheadMappingCacheSize(8));
        invalid(() -> validateAheadMappingCacheSize(-1));
        invalid(() -> validateAheadMappingCacheSize(3));
        valid(() -> validateUnmappingCacheSize(32));
        invalid(() -> validateUnmappingCacheSize(0));
        invalid(() -> validateUnmappingCacheSize(3));
    }

    @Test
    void hugePageSizesMustBeMultiplesOfTheHugePageSize() {
        final long hugePageSize = 2 * 1024 * 1024;
        final File file = new File("huge.map");
        final MappingConfig valid = MappingConfig.configure()
                .regionSize((int) hugePageSize)
                .overlapSize(0)
                .minFileSize(0)
                .maxFileSize(64 * hugePageSize)
                .toImmutableConfig();
        assertDoesNotThrow(() -> validateHugePageSizes(valid, hugePageSize, file));
        assertDoesNotThrow(() -> validateHugePageSizes(MappingConfig.configure().overlapSize(64 * 1024)
                .toImmutableConfig(), 0, file), "not on hugetlbfs");
        final IllegalArgumentException overlap = assertThrows(IllegalArgumentException.class, () ->
                validateHugePageSizes(MappingConfig.configure(valid).overlapSize(64 * 1024).toImmutableConfig(),
                        hugePageSize, file));
        assertEquals("Overlap size 65536 is not a multiple of the huge page size 2097152 of hugetlbfs: huge.map",
                overlap.getMessage());
        assertThrows(IllegalArgumentException.class, () -> validateHugePageSizes(MappingConfig.configure(valid)
                .regionSize(1024 * 1024).overlapSize(0).toImmutableConfig(), hugePageSize, file));
    }
}
