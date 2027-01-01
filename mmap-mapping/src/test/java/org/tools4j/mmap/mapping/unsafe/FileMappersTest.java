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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.tools4j.mmap.core.unsafe.ContiguousMappingSupport;
import org.tools4j.mmap.core.unsafe.ContiguousMappings;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.FileInitialiser;
import org.tools4j.mmap.mapping.config.MappingConfig;
import org.tools4j.mmap.mapping.config.MappingConfigurations;
import org.tools4j.mmap.mapping.config.MappingStrategyConfig;
import org.tools4j.mmap.mapping.config.MirrorMappingMode;

import java.io.File;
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
                .overlap(true)
                .mappingStrategy(strategy);
    }

    @Test
    void createUsesConcurrentRollingFileMapperOnlyForAsyncMapping() {
        final File file = tempDir.resolve("create.map").toFile();
        try (final FileMapper mapper = FileMappers.create(file, AccessMode.READ_WRITE,
                rollingConfig(MappingStrategyConfig.getDefaultAsync(), 4))) {
            assertInstanceOf(ConcurrentRollingFileMapper.PerThreadFileMapper.class, mapper);
        }
        try (final FileMapper mapper = FileMappers.create(file, AccessMode.READ_ONLY,
                rollingConfig(MappingStrategyConfig.getDefaultAsync(), 4))) {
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
    void mappingLimitIsMaxFileSizeUnlessRollingOrReadOnly() {
        final File file = tempDir.resolve("limit.map").toFile();
        final MappingConfig expandable = MappingConfig.configure()
                .rollFiles(false).expandFile(true).minFileSize(0).maxFileSize(MAX_FILE_SIZE).regionSize(REGION_SIZE)
                .overlap(true);
        final MappingConfig fixed = MappingConfig.configure(expandable).expandFile(false);
        try (final FileMapper mapper = FileMappers.create(file, AccessMode.READ_WRITE, expandable)) {
            assertInstanceOf(ExpandableSizeFileMapper.class, mapper);
            assertEquals(MAX_FILE_SIZE, mapper.mappingLimit());
        }
        try (final FileMapper mapper = FileMappers.create(file, AccessMode.READ_WRITE, fixed)) {
            assertInstanceOf(FixedSizeFileMapper.class, mapper);
            assertEquals(MAX_FILE_SIZE, mapper.mappingLimit());
            assertEquals(MAX_FILE_SIZE, file.length(), "fixed size file");
        }
        try (final FileMapper mapper = FileMappers.create(file, AccessMode.READ_ONLY, fixed)) {
            assertInstanceOf(ReadOnlyFileMapper.class, mapper);
            assertEquals(Long.MAX_VALUE, mapper.mappingLimit());
        }
        for (final MappingStrategyConfig strategy : new MappingStrategyConfig[] {
                MappingStrategyConfig.getDefaultSync(), MappingStrategyConfig.getDefaultAsync()}) {
            for (final AccessMode accessMode : AccessMode.values()) {
                try (final FileMapper mapper = FileMappers.create(file, accessMode,
                        rollingConfig(strategy, 4))) {
                    assertEquals(Long.MAX_VALUE, mapper.mappingLimit(), mapper.toString());
                }
            }
        }
    }

    @Test
    void createRejectsSingleOpenFileForAsyncMapping() {
        assertThrows(IllegalArgumentException.class, () -> FileMappers.create(tempDir.resolve("one.map").toFile(),
                AccessMode.READ_WRITE, rollingConfig(MappingStrategyConfig.getDefaultAsync(), 1)));
    }

    @Test
    void createRejectsTooFewOpenFilesForMirrorMappingWithAsyncMapping() {
        assumeTrue(ContiguousMappings.support(false) == ContiguousMappingSupport.SUPPORTED, "mirror mapping");
        final File file = tempDir.resolve("mirror.map").toFile();
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> FileMappers.create(
                file, AccessMode.READ_WRITE, rollingConfig(MappingStrategyConfig.getDefaultAsync(), 3)));
        assertTrue(e.getMessage().contains("maxOpenFiles is 3"), e.getMessage());
        assertTrue(e.getMessage().contains(MappingConfigurations.MAX_OPEN_FILES_PROPERTY), e.getMessage());
        assertTrue(e.getMessage().contains(MappingConfigurations.MIRROR_MAPPING_PROPERTY + "=OFF"), e.getMessage());
        System.setProperty(MappingConfigurations.MIRROR_MAPPING_PROPERTY, MirrorMappingMode.OFF.name());
        try (final FileMapper mapper = FileMappers.create(file, AccessMode.READ_WRITE,
                rollingConfig(MappingStrategyConfig.getDefaultAsync(), 2))) {
            assertFalse(mapper.continuousAcrossFiles(), "mirror mapping off");
        } finally {
            System.clearProperty(MappingConfigurations.MIRROR_MAPPING_PROPERTY);
        }
        try (final FileMapper mapper = FileMappers.create(file, AccessMode.READ_WRITE,
                rollingConfig(MappingStrategyConfig.getDefaultAsync(), 4))) {
            assertTrue(mapper.continuousAcrossFiles(), "mirror mapping");
        }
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
                REGION_SIZE, false, 0, 3, FILE_INITIALISER)) {
            final FileMapper sibling = FileMappers.forThread(concurrent);
            assertNotSame(concurrent, sibling);
            assertNotSame(sibling, FileMappers.forThread(sibling));
        }
    }

    @Test
    void forThreadRejectsSingleThreadedFileMapper() {
        try (final FileMapper rolling = RollingFileMapper.forReadWrite(tempDir.resolve("rolling.map").toFile(),
                AccessMode.READ_WRITE, false, 0, MAX_FILE_SIZE, REGION_SIZE, false, 0, 2, FILE_INITIALISER)) {
            assertThrows(IllegalArgumentException.class, () -> FileMappers.forThread(rolling));
        }
    }

    @Test
    void forThreadRejectsNull() {
        assertThrows(NullPointerException.class, () -> FileMappers.forThread(null));
    }
}
