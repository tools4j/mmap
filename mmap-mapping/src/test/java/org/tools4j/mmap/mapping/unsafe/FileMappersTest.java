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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.DynamicMapping;
import org.tools4j.mmap.mapping.api.FileInitialiser;
import org.tools4j.mmap.mapping.api.Mappings;
import org.tools4j.mmap.mapping.api.OpenMode;
import org.tools4j.mmap.mapping.config.MappingConfig;
import org.tools4j.mmap.mapping.config.MappingConfigurations;
import org.tools4j.mmap.mapping.config.MappingStrategyConfig;

import java.io.File;
import java.io.UncheckedIOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.tools4j.mmap.mapping.impl.Constants.REGION_SIZE_GRANULARITY;

/**
 * Unit test for {@link FileMappers}.
 */
class FileMappersTest {

    private static final int REGION_SIZE = (int) REGION_SIZE_GRANULARITY;
    private static final long MAX_FILE_SIZE = 2L * REGION_SIZE;
    private static final FileInitialiser FILE_INITIALISER = FileInitialiser.LAZY;

    @TempDir
    Path tempDir;

    private static MappingConfig rollingConfig(final MappingStrategyConfig strategy, final int maxOpenFiles) {
        return MappingConfig.configure()
                .rollFiles(true)
                .maxFileSize(MAX_FILE_SIZE)
                .maxOpenFiles(maxOpenFiles)
                .regionSize(REGION_SIZE)
                .overlapSize(REGION_SIZE)
                .mappingStrategy(strategy);
    }

    @Test
    void createUsesConcurrentRollingFileMapperOnlyForAsyncMapping() {
        final File file = tempDir.resolve("create.map").toFile();
        try (final FileMapper mapper = FileMappers.create(file, AccessMode.READ_WRITE,
                rollingConfig(MappingStrategyConfig.getDefaultAsyncMapAhead(), 2))) {
            assertInstanceOf(ConcurrentRollingFileMapper.PerThreadFileMapper.class, mapper);
        }
        try (final FileMapper mapper = FileMappers.create(file, AccessMode.READ_ONLY,
                rollingConfig(MappingStrategyConfig.getDefaultAsyncMapAhead(), 2))) {
            assertInstanceOf(ConcurrentRollingFileMapper.PerThreadFileMapper.class, mapper);
        }
        //async unmapping only: unmapping is thread-safe, and a single open file suffices
        try (final FileMapper mapper = FileMappers.create(file, AccessMode.READ_WRITE,
                rollingConfig(MappingStrategyConfig.getDefaultSyncWithAsyncUnmapping(), 1))) {
            assertInstanceOf(RollingFileMapper.class, mapper);
        }
        try (final FileMapper mapper = FileMappers.create(file, AccessMode.READ_WRITE,
                rollingConfig(MappingStrategyConfig.getDefaultSync(), 1))) {
            assertInstanceOf(RollingFileMapper.class, mapper);
        }
    }

    @Test
    void mappingLimitIsMaxFileSizePlusOverlapUnlessRollingOrReadOnly() {
        final File file = tempDir.resolve("limit.map").toFile();
        final int overlapSize = (int) REGION_SIZE_GRANULARITY;
        final MappingConfig expandable = MappingConfig.configure()
                .rollFiles(false).expandFile(true).minFileSize(0).maxFileSize(MAX_FILE_SIZE).regionSize(REGION_SIZE)
                .overlapSize(overlapSize);
        final MappingConfig fixed = MappingConfig.configure(expandable).expandFile(false);
        try (final FileMapper mapper = FileMappers.create(file, AccessMode.READ_WRITE, expandable)) {
            assertInstanceOf(ExpandableSizeFileMapper.class, mapper);
            assertEquals(MAX_FILE_SIZE + overlapSize, mapper.mappingLimit());
        }
        try (final FileMapper mapper = FileMappers.create(file, AccessMode.READ_WRITE, fixed)) {
            assertInstanceOf(FixedSizeFileMapper.class, mapper);
            assertEquals(MAX_FILE_SIZE + overlapSize, mapper.mappingLimit());
            assertEquals(MAX_FILE_SIZE + overlapSize, file.length(), "fixed size file");
        }
        try (final FileMapper mapper = FileMappers.create(file, AccessMode.READ_ONLY, fixed)) {
            assertInstanceOf(ReadOnlyFileMapper.class, mapper);
            assertEquals(Long.MAX_VALUE, mapper.mappingLimit());
        }
        for (final MappingStrategyConfig strategy : new MappingStrategyConfig[] {
                MappingStrategyConfig.getDefaultSync(), MappingStrategyConfig.getDefaultAsyncMapAhead()}) {
            for (final AccessMode accessMode : AccessMode.values()) {
                try (final FileMapper mapper = FileMappers.create(file, accessMode,
                        rollingConfig(strategy, 2))) {
                    assertEquals(Long.MAX_VALUE, mapper.mappingLimit(), mapper.toString());
                }
            }
        }
    }

    @Test
    void createRejectsSingleOpenFileForAsyncMapping() {
        assertThrows(IllegalArgumentException.class, () -> FileMappers.create(tempDir.resolve("one.map").toFile(),
                AccessMode.READ_WRITE, rollingConfig(MappingStrategyConfig.getDefaultAsyncMapAhead(), 1)));
    }

    @Test
    void forThreadReturnsThreadSafeFileMapperItself() {
        final FileMapper fileMapper = mock(FileMapper.class);
        assertSame(fileMapper, FileMappers.forThread(fileMapper));
    }

    @Test
    void forThreadReturnsNewPerThreadFileMapperForConcurrentRollingFileMapper() {
        try (final FileMapper concurrent = ConcurrentRollingFileMapper.forReadWrite(
                tempDir.resolve("concurrent.map").toFile(), AccessMode.READ_WRITE, false, 0, MAX_FILE_SIZE,
                REGION_SIZE, 0, 0, 3, FILE_INITIALISER)) {
            final FileMapper sibling = FileMappers.forThread(concurrent);
            assertNotSame(concurrent, sibling);
            assertNotSame(sibling, FileMappers.forThread(sibling));
        }
    }

    @Test
    void forThreadRejectsSingleThreadedFileMapper() {
        try (final FileMapper rolling = RollingFileMapper.forReadWrite(tempDir.resolve("rolling.map").toFile(),
                AccessMode.READ_WRITE, false, 0, MAX_FILE_SIZE, REGION_SIZE, 0, 0, 2, FILE_INITIALISER)) {
            assertThrows(IllegalArgumentException.class, () -> FileMappers.forThread(rolling));
        }
    }

    @Test
    void autoOverlapSizeIsChosenForTheFile() {
        final File file = tempDir.resolve("file.mmap").toFile();
        final MappingConfig set = MappingConfig.configure().regionSize(REGION_SIZE).overlapSize(0);
        assertSame(set, FileMappers.resolveOverlapSize(file, set));
        final MappingConfig auto = MappingConfig.configure().regionSize(2 * MappingConfigurations.OVERLAP_SIZE_DEFAULT);
        assertEquals(MappingConfig.OVERLAP_SIZE_AUTO, auto.overlapSize());
        assertEquals(MappingConfigurations.OVERLAP_SIZE_DEFAULT,
                FileMappers.resolveOverlapSize(file, auto).overlapSize(), "not on hugetlbfs");
    }

    @Test
    void autoOverlapSizeOfAFileInAMissingDirectoryIsRejected() {
        final File file = tempDir.resolve("missing/file.mmap").toFile();
        final MappingConfig auto = MappingConfig.configure();
        final UncheckedIOException e = assertThrows(UncheckedIOException.class,
                () -> Mappings.dynamicMapping(file, OpenMode.READ_ONLY_LAZY, auto));
        assertInstanceOf(NoSuchFileException.class, e.getCause());
        try (DynamicMapping mapping = Mappings.dynamicMapping(file, OpenMode.READ_ONLY_LAZY,
                MappingConfig.configure().overlapSize(0))) {
            assertFalse(mapping.moveTo(0), "explicit overlap: waits for the file");
        }
    }

    @Test
    void autoOverlapSizeGreaterThanTheRegionSizeIsRejectedNamingTheProperty() {
        assumeTrue(REGION_SIZE < MappingConfigurations.OVERLAP_SIZE_DEFAULT, "pages smaller than 64 KB");
        final File file = tempDir.resolve("file.mmap").toFile();
        final MappingConfig auto = MappingConfig.configure().regionSize(REGION_SIZE);
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> FileMappers.create(file, AccessMode.READ_WRITE, auto));
        assertTrue(e.getMessage().contains(MappingConfigurations.OVERLAP_SIZE_PROPERTY), e.getMessage());
        assertFalse(file.exists());
    }

    @Test
    void regionMapperRejectsAutoOverlapSize() {
        final MappingConfig auto = MappingConfig.configure().regionSize(REGION_SIZE);
        assertThrows(IllegalArgumentException.class, () -> RegionMappers.create(mock(FileMapper.class), auto));
    }

    @Test
    void forThreadRejectsNull() {
        assertThrows(NullPointerException.class, () -> FileMappers.forThread(null));
    }
}
