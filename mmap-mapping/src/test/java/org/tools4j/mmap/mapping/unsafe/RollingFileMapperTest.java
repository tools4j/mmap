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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;
import org.tools4j.mmap.core.unsafe.ContiguousMappingSupport;
import org.tools4j.mmap.core.unsafe.ContiguousMappings;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.FileInitialiser;
import org.tools4j.mmap.mapping.config.MappingConfigurations;
import org.tools4j.mmap.mapping.config.MirrorMappingMode;
import org.tools4j.mmap.mapping.impl.RollingFiles;

import java.io.File;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_ADDRESS;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_POSITION;
import static org.tools4j.mmap.mapping.impl.Constants.REGION_SIZE_GRANULARITY;
import static org.tools4j.mmap.mapping.unsafe.MappingMode.MAP_IF_EXISTS;
import static org.tools4j.mmap.mapping.unsafe.MappingMode.MAP_OR_CREATE;

/**
 * Unit test for {@link RollingFileMapper}: rolling a logical position range over multiple files, file naming, creating
 * files ahead and limiting the number of open files.
 */
class RollingFileMapperTest {
    private static final int REGION_SIZE = (int) REGION_SIZE_GRANULARITY;
    private static final int REGIONS_PER_FILE = 2;
    private static final long MAX_FILE_SIZE = (long) REGIONS_PER_FILE * REGION_SIZE;
    private static final FileInitialiser FILE_INITIALISER = FileInitialiser.LAZY;
    private static final com.sun.management.ThreadMXBean THREAD_MX_BEAN =
            (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    private static final int ALLOCATION_WARMUP_MAPPINGS = 20_000;
    private static final int ALLOCATION_MEASURED_MAPPINGS = 10_000;

    @TempDir
    Path tempDir;

    private File baseFile(final String name) {
        return tempDir.resolve(name).toFile();
    }

    private static FileMapper readWrite(final File baseFile,
                                        final boolean expandFile,
                                        final int filesToCreateAhead,
                                        final int maxOpenFiles) {
        return RollingFileMapper.forReadWrite(baseFile, AccessMode.READ_WRITE, expandFile, 0, MAX_FILE_SIZE,
                REGION_SIZE, false, filesToCreateAhead, maxOpenFiles, FILE_INITIALISER);
    }

    private static FileMapper readOnly(final File baseFile, final int maxOpenFiles) {
        return RollingFileMapper.forReadOnly(baseFile, MAX_FILE_SIZE, REGION_SIZE, false, maxOpenFiles,
                FILE_INITIALISER);
    }

    private static long position(final int region) {
        return (long) region * REGION_SIZE;
    }

    private static void writeRegions(final FileMapper mapper, final int regions) {
        for (int region = 0; region < regions; region++) {
            final long address = mapper.map(position(region), REGION_SIZE, MAP_OR_CREATE);
            assertNotEquals(NULL_ADDRESS, address, "region " + region);
            final MutableMemoryBuffer buffer = TestBuffers.wrap(address, REGION_SIZE);
            buffer.putLong(0, valueFor(region));
            buffer.putLong(REGION_SIZE - Long.BYTES, ~valueFor(region));
            mapper.unmap(position(region), address, REGION_SIZE);
        }
    }

    private static void assertRegions(final FileMapper mapper, final int regions) {
        for (int region = 0; region < regions; region++) {
            final long address = mapper.map(position(region), REGION_SIZE, MAP_OR_CREATE);
            assertNotEquals(NULL_ADDRESS, address, "region " + region);
            final MutableMemoryBuffer buffer = TestBuffers.wrap(address, REGION_SIZE);
            assertEquals(valueFor(region), buffer.getLong(0), "region " + region);
            assertEquals(~valueFor(region), buffer.getLong(REGION_SIZE - Long.BYTES), "region " + region);
            mapper.unmap(position(region), address, REGION_SIZE);
        }
    }

    private static long valueFor(final int region) {
        return 0x1234_5678_0000_0000L + region;
    }

    /**
     * With mirror mapping, the window of the last region of a file continues with the first region of the next file,
     * which writers create and readers wait for; syncing a range across the file end syncs both files. With one open
     * file, closing files is deferred until the window is mapped.
     */
    @ParameterizedTest(name = "expandFile={0}, maxOpenFiles={1}")
    @CsvSource({"false, 1", "true, 1", "false, 2", "true, 2"})
    void mirrorWindowContinuesInNextFile(final boolean expandFile, final int maxOpenFiles) {
        assumeTrue(ContiguousMappings.support(false) == ContiguousMappingSupport.SUPPORTED, "mirror mapping");
        final File baseFile = baseFile("mirror.map");
        final int windowSize = 2 * REGION_SIZE;
        final long value = 0x0102030405060708L;
        final long lastRegion = position(REGIONS_PER_FILE - 1);
        final int fileEnd = REGION_SIZE - Integer.BYTES;
        try (final FileMapper writer = RollingFileMapper.forReadWrite(baseFile, AccessMode.READ_WRITE, expandFile, 0,
                MAX_FILE_SIZE, REGION_SIZE, true, 0, maxOpenFiles, FILE_INITIALISER);
             final FileMapper reader = RollingFileMapper.forReadOnly(baseFile, MAX_FILE_SIZE, REGION_SIZE, true, 1,
                     FILE_INITIALISER)) {
            assertTrue(writer.continuousAcrossFiles(), "writer");
            assertTrue(reader.continuousAcrossFiles(), "reader");
            writer.unmap(0, writer.map(0, windowSize, MAP_OR_CREATE), windowSize);
            assertEquals(NULL_ADDRESS, reader.map(lastRegion, windowSize, MAP_IF_EXISTS), "next file missing");
            assertEquals(NULL_ADDRESS, writer.map(lastRegion, windowSize, MAP_IF_EXISTS), "next file not created");

            final long address = writer.map(lastRegion, windowSize, MAP_OR_CREATE);
            assertNotEquals(NULL_ADDRESS, address);
            TestBuffers.wrap(address, windowSize).putLong(fileEnd, value);
            final long syncs = writer.syncCount();
            writer.sync(lastRegion, address, fileEnd, Long.BYTES);
            assertEquals(syncs + 2, writer.syncCount(), "both files synced");
            writer.unmap(lastRegion, address, windowSize);

            final long read = reader.map(lastRegion, windowSize, MAP_IF_EXISTS);
            assertNotEquals(NULL_ADDRESS, read, "next file created by the writer");
            assertEquals(value, TestBuffers.wrap(read, windowSize).getLong(fileEnd), "across the file end");
            reader.unmap(lastRegion, read, windowSize);
            final long nextFile = position(REGIONS_PER_FILE);
            final long next = reader.map(nextFile, REGION_SIZE, MAP_IF_EXISTS);
            assertEquals((int) (value >>> Integer.SIZE), TestBuffers.wrap(next, REGION_SIZE).getInt(0), "next file");
            reader.unmap(nextFile, next, REGION_SIZE);
        }
        assertEquals(MAX_FILE_SIZE, baseFile("mirror_0.map").length(), "file 0 without tail");
        assertEquals(expandFile ? REGION_SIZE : MAX_FILE_SIZE, baseFile("mirror_1.map").length(), "file 1");
    }

    /**
     * A writer not mirror mapping creates the next file up to a region when mapping the last region of a file, so
     * that a reader mirror mapping finds the window before the writer rolls to the next file.
     */
    @ParameterizedTest(name = "expandFile={0}, maxOpenFiles={1}")
    @CsvSource({"false, 1", "true, 1", "false, 2", "true, 2"})
    void lastRegionMappedWithoutMirrorMappingCreatesNextFileForMirroringReaders(final boolean expandFile, final int maxOpenFiles) {
        assumeTrue(ContiguousMappings.support(false) == ContiguousMappingSupport.SUPPORTED, "mirror mapping");
        final File baseFile = baseFile("next.map");
        final int windowSize = 2 * REGION_SIZE;
        final long lastRegion = MAX_FILE_SIZE - REGION_SIZE;
        final int lastLong = REGION_SIZE - Long.BYTES;
        final long value = 0x0102030405060708L;
        final FileMapper writer;
        System.setProperty(MappingConfigurations.MIRROR_MAPPING_PROPERTY, MirrorMappingMode.OFF.name());
        try {
            writer = RollingFileMapper.forReadWrite(baseFile, AccessMode.READ_WRITE, expandFile, 0, MAX_FILE_SIZE,
                    REGION_SIZE, true, 0, maxOpenFiles, FILE_INITIALISER);
        } finally {
            System.clearProperty(MappingConfigurations.MIRROR_MAPPING_PROPERTY);
        }
        try (writer;
             final FileMapper reader = RollingFileMapper.forReadOnly(baseFile, MAX_FILE_SIZE, REGION_SIZE, true, 1,
                     FILE_INITIALISER)) {
            assertFalse(writer.continuousAcrossFiles(), "writer");
            assertTrue(reader.continuousAcrossFiles(), "reader");
            writer.unmap(0, writer.map(0, REGION_SIZE, MAP_OR_CREATE), REGION_SIZE);
            final File nextFile = RollingFiles.fileForIndex(baseFile, 1);
            assertFalse(nextFile.exists(), "next file before mapping the last region");
            assertEquals(NULL_ADDRESS, reader.map(lastRegion, windowSize, MAP_IF_EXISTS), "before");

            final long address = writer.map(lastRegion, REGION_SIZE, MAP_OR_CREATE);
            assertNotEquals(NULL_ADDRESS, address);
            TestBuffers.wrap(address, REGION_SIZE).putLong(lastLong, value);
            writer.unmap(lastRegion, address, REGION_SIZE);
            assertTrue(nextFile.length() >= REGION_SIZE, "next file length " + nextFile.length());

            final long window = reader.map(lastRegion, windowSize, MAP_IF_EXISTS);
            assertNotEquals(NULL_ADDRESS, window, "window of the last region");
            assertEquals(value, TestBuffers.wrap(window, windowSize).getLong(lastLong));
            reader.unmap(lastRegion, window, windowSize);
        }
    }

    /** Mapping and unmapping the mirror window of a file and the next one, both open, allocates nothing */
    @Test
    void mirrorWindowMappingAllocatesNoGarbage() {
        assumeTrue(ContiguousMappings.support(false) == ContiguousMappingSupport.SUPPORTED, "mirror mapping");
        final int windowSize = 2 * REGION_SIZE;
        final long lastRegion = position(REGIONS_PER_FILE - 1);
        try (final FileMapper mapper = RollingFileMapper.forReadWrite(baseFile("allocation.map"),
                AccessMode.READ_WRITE, false, 0, MAX_FILE_SIZE, REGION_SIZE, true, 0, 2, FILE_INITIALISER)) {
            mapAndUnmap(mapper, lastRegion, windowSize, ALLOCATION_WARMUP_MAPPINGS);
            final long before = THREAD_MX_BEAN.getCurrentThreadAllocatedBytes();
            mapAndUnmap(mapper, lastRegion, windowSize, ALLOCATION_MEASURED_MAPPINGS);
            final long allocated = THREAD_MX_BEAN.getCurrentThreadAllocatedBytes() - before;
            //NOTE: tolerates sporadic bytes, e.g. when the JIT deoptimizes, not an allocation per mapping
            assertTrue(allocated < ALLOCATION_MEASURED_MAPPINGS,
                    "allocated " + allocated + " bytes mapping " + ALLOCATION_MEASURED_MAPPINGS + " windows");
        }
    }

    private static void mapAndUnmap(final FileMapper mapper, final long position, final int length, final int times) {
        for (int i = 0; i < times; i++) {
            final long address = mapper.map(position, length, MAP_OR_CREATE);
            assertNotEquals(NULL_ADDRESS, address);
            mapper.unmap(position, address, length);
        }
    }

    @ParameterizedTest(name = "expandFile={0}")
    @ValueSource(booleans = {false, true})
    void mappingsLieWithinOneFileWithoutTail(final boolean expandFile) {
        final File baseFile = baseFile("window.map");
        final int windowSize = 2 * REGION_SIZE;
        final long value = 0x0102030405060708L;
        final long lastRegion = position(REGIONS_PER_FILE - 1);
        try (final FileMapper mapper = RollingFileMapper.forReadWrite(baseFile, AccessMode.READ_WRITE, expandFile, 0,
                MAX_FILE_SIZE, REGION_SIZE, false, 0, 2, FILE_INITIALISER)) {
            final long address = mapper.map(0, windowSize, MAP_OR_CREATE);
            TestBuffers.wrap(address, windowSize).putLong(REGION_SIZE, value);
            mapper.unmap(0, address, windowSize);
            assertThrows(IllegalArgumentException.class, () -> mapper.map(lastRegion, windowSize, MAP_OR_CREATE),
                    "beyond the end of the file");
            final long last = mapper.map(lastRegion, REGION_SIZE, MAP_OR_CREATE);
            assertEquals(value, TestBuffers.wrap(last, REGION_SIZE).getLong(0), "written through the window");
            mapper.unmap(lastRegion, last, REGION_SIZE);
            final long nextFile = position(REGIONS_PER_FILE);
            mapper.unmap(nextFile, mapper.map(nextFile, REGION_SIZE, MAP_OR_CREATE), REGION_SIZE);
        }
        assertEquals(MAX_FILE_SIZE, baseFile("window_0.map").length(), "file 0 without tail");
        assertEquals(expandFile ? REGION_SIZE : MAX_FILE_SIZE, baseFile("window_1.map").length(), "file 1");
        try (final FileMapper reader = RollingFileMapper.forReadOnly(baseFile, MAX_FILE_SIZE, REGION_SIZE, false, 2,
                FILE_INITIALISER)) {
            final long address = reader.map(0, windowSize, MAP_OR_CREATE);
            assertNotEquals(NULL_ADDRESS, address);
            assertEquals(value, TestBuffers.wrap(address, windowSize).getLong(REGION_SIZE), "read back");
            reader.unmap(0, address, windowSize);
        }
    }

    @ParameterizedTest(name = "expandFile={0}")
    @ValueSource(booleans = {false, true})
    void writesRollOverFilesAndCanBeReadBack(final boolean expandFile) {
        final File baseFile = baseFile("data.map");
        try (final FileMapper mapper = readWrite(baseFile, expandFile, 0, 2)) {
            assertEquals(AccessMode.READ_WRITE, mapper.accessMode());
            writeRegions(mapper, 3 * REGIONS_PER_FILE);
        }
        for (int fileIndex = 0; fileIndex < 3; fileIndex++) {
            final File file = baseFile("data_" + fileIndex + ".map");
            assertTrue(file.isFile(), file.toString());
            assertEquals(MAX_FILE_SIZE, file.length(), file.toString());
        }
        assertFalse(baseFile("data_3.map").exists());
        assertFalse(baseFile.exists(), "base file itself is never created");

        try (final FileMapper mapper = readOnly(baseFile, 1)) {
            assertEquals(AccessMode.READ_ONLY, mapper.accessMode());
            assertRegions(mapper, 3 * REGIONS_PER_FILE);
            assertEquals(NULL_ADDRESS, mapper.map(position(3 * REGIONS_PER_FILE), REGION_SIZE, MAP_OR_CREATE),
                    "read-only mapping of file that does not exist");
        }
    }

    @Test
    void expandableFilesGrowOnDemand() {
        final File baseFile = baseFile("grow.map");
        try (final FileMapper mapper = readWrite(baseFile, true, 0, 2)) {
            writeRegions(mapper, 1);
            assertEquals(REGION_SIZE, baseFile("grow_0.map").length());
        }
    }

    @Test
    void fileNameWithoutExtension() {
        final File baseFile = baseFile("data");
        try (final FileMapper mapper = readWrite(baseFile, false, 0, 2)) {
            writeRegions(mapper, REGIONS_PER_FILE + 1);
        }
        assertTrue(baseFile("data_0").isFile());
        assertTrue(baseFile("data_1").isFile());
    }

    @Test
    void filesAreCreatedAhead() {
        final File baseFile = baseFile("ahead.map");
        try (final FileMapper mapper = readWrite(baseFile, false, 2, 3)) {
            writeRegions(mapper, 1);
            assertTrue(baseFile("ahead_0.map").isFile());
            assertTrue(baseFile("ahead_1.map").isFile());
            assertTrue(baseFile("ahead_2.map").isFile());
            assertFalse(baseFile("ahead_3.map").exists());
        }
    }

    @Test
    void filesCreatedAheadRespectMaxOpenFiles() {
        final File baseFile = baseFile("ahead.map");
        try (final FileMapper mapper = readWrite(baseFile, false, 1, 2)) {
            writeRegions(mapper, 4 * REGIONS_PER_FILE);
            assertTrue(mapper.toString().contains("|openFiles=2|"), mapper.toString());
        }
        try (final FileMapper mapper = readOnly(baseFile, 2)) {
            assertRegions(mapper, 4 * REGIONS_PER_FILE);
        }
    }

    @Test
    void leastRecentlyUsedFileIsClosedWhenExceedingMaxOpenFiles() {
        final File baseFile = baseFile("lru.map");
        try (final FileMapper mapper = readWrite(baseFile, false, 0, 2)) {
            writeRegions(mapper, 3 * REGIONS_PER_FILE);
            assertTrue(mapper.toString().contains("|openFiles=2|"), mapper.toString());
            //file 0 was closed and is reopened; data is still there
            assertRegions(mapper, REGIONS_PER_FILE);
            assertTrue(mapper.toString().contains("|openFiles=2|"), mapper.toString());
        }
    }

    @Test
    void unmapReleasesMappingOfOpenFile() {
        try (final FileMapper mapper = readWrite(baseFile("open.map"), false, 0, 1)) {
            final long address = mapper.map(position(0), REGION_SIZE, MAP_OR_CREATE);
            final Path file0 = OsMappings.realPath(baseFile("open_0.map"));
            assertTrue(OsMappings.isMapped(file0));
            mapper.unmap(position(0), address, REGION_SIZE);
            assertFalse(OsMappings.isMapped(file0));
        }
    }

    @Test
    void unmapReleasesMappingOfAlreadyClosedFile() {
        try (final FileMapper mapper = readWrite(baseFile("evicted.map"), false, 0, 1)) {
            final long address0 = mapper.map(position(0), REGION_SIZE, MAP_OR_CREATE);
            final Path file0 = OsMappings.realPath(baseFile("evicted_0.map"));
            final long address1 = mapper.map(position(REGIONS_PER_FILE), REGION_SIZE, MAP_OR_CREATE);//closes file 0
            assertTrue(mapper.toString().contains("|openFiles=1|"), mapper.toString());
            assertTrue(OsMappings.isMapped(file0), "mapping outlives closing its file");
            mapper.unmap(position(0), address0, REGION_SIZE);
            assertFalse(OsMappings.isMapped(file0), "region of closed file must still be unmapped");
            mapper.unmap(position(REGIONS_PER_FILE), address1, REGION_SIZE);
        }
    }

    @Test
    void syncOpensClosedFileOfMappingAgain() throws IOException {
        final File baseFile = baseFile("sync.map");
        try (final FileMapper mapper = readWrite(baseFile, false, 0, 1)) {
            final long address0 = mapper.map(position(1), REGION_SIZE, MAP_OR_CREATE);
            final long address1 = mapper.map(position(REGIONS_PER_FILE), REGION_SIZE, MAP_OR_CREATE);//closes file 0
            TestBuffers.wrap(address0, REGION_SIZE).putLong(8, valueFor(1));
            mapper.sync(position(1), address0, 8, Long.BYTES);
            assertTrue(mapper.toString().contains("|openFiles=1|"), mapper.toString());
            mapper.sync(position(REGIONS_PER_FILE), address1, 0, REGION_SIZE);//closes file 0 again
            mapper.unmap(position(1), address0, REGION_SIZE);
            mapper.unmap(position(REGIONS_PER_FILE), address1, REGION_SIZE);
        }
        final byte[] file0 = Files.readAllBytes(baseFile("sync_0.map").toPath());
        assertEquals(valueFor(1), ByteBuffer.wrap(file0).order(ByteOrder.LITTLE_ENDIAN).getLong(REGION_SIZE + 8));
    }

    @Test
    void syncOfPositionWithoutFileThrowsAndCreatesNoFile() {
        try (final FileMapper mapper = readWrite(baseFile("sync-missing.map"), false, 0, 2)) {
            final long address = mapper.map(position(0), REGION_SIZE, MAP_OR_CREATE);
            assertThrows(IllegalStateException.class,
                    () -> mapper.sync(position(3 * REGIONS_PER_FILE), address, 0, REGION_SIZE));
            assertFalse(baseFile("sync-missing_3.map").exists());
            mapper.unmap(position(0), address, REGION_SIZE);
        }
    }

    @Test
    void nextFilePositionIsStartOfNextFileIfFileExistsAndCreatesNoFile() {
        try (final FileMapper mapper = readWrite(baseFile("next.map"), false, 0, 1)) {
            final long address0 = mapper.map(position(0), REGION_SIZE, MAP_OR_CREATE);
            final long address2 = mapper.map(position(2 * REGIONS_PER_FILE), REGION_SIZE, MAP_OR_CREATE);//closes file 0
            assertEquals(position(REGIONS_PER_FILE), mapper.nextFilePosition(position(1)), "file 0 closed, exists");
            assertEquals(position(3 * REGIONS_PER_FILE), mapper.nextFilePosition(position(2 * REGIONS_PER_FILE + 1)),
                    "file 2 open");
            assertEquals(NULL_POSITION, mapper.nextFilePosition(position(REGIONS_PER_FILE)), "file 1 missing");
            assertFalse(baseFile("next_1.map").exists());
            mapper.unmap(position(0), address0, REGION_SIZE);
            mapper.unmap(position(2 * REGIONS_PER_FILE), address2, REGION_SIZE);
            mapper.close();
            assertThrows(IllegalStateException.class, () -> mapper.nextFilePosition(position(1)));
        }
    }

    @Test
    void syncOfReadOnlyMapperDoesNothingAndClosedMapperRejectsSync() {
        final File baseFile = baseFile("sync-ro.map");
        try (final FileMapper writer = readWrite(baseFile, false, 0, 2)) {
            writeRegions(writer, 2 * REGIONS_PER_FILE);
        }
        final FileMapper mapper = readOnly(baseFile, 1);
        final long address0 = mapper.map(position(0), REGION_SIZE, MAP_OR_CREATE);
        final long address1 = mapper.map(position(REGIONS_PER_FILE), REGION_SIZE, MAP_OR_CREATE);//closes file 0
        mapper.sync(position(0), address0, 0, REGION_SIZE);
        assertTrue(mapper.toString().contains("|openFiles=1|"), mapper.toString());
        mapper.unmap(position(0), address0, REGION_SIZE);
        mapper.unmap(position(REGIONS_PER_FILE), address1, REGION_SIZE);
        mapper.close();
        assertThrows(IllegalStateException.class, () -> mapper.sync(position(0), address0, 0, REGION_SIZE));
    }

    @Test
    void negativePositionIsNotMapped() {
        try (final FileMapper mapper = readWrite(baseFile("neg.map"), false, 0, 2)) {
            assertEquals(NULL_ADDRESS, mapper.map(-REGION_SIZE, REGION_SIZE, MAP_OR_CREATE));
        }
    }

    @Test
    void mappingMustLieWithinOneFile() {
        try (final FileMapper mapper = readWrite(baseFile("len.map"), false, 0, 2)) {
            final long lastRegion = MAX_FILE_SIZE - REGION_SIZE;
            assertThrows(IllegalArgumentException.class, () -> mapper.map(lastRegion, 2L * REGION_SIZE, MAP_OR_CREATE));
            assertThrows(IllegalArgumentException.class, () -> mapper.map(0, 0, MAP_OR_CREATE));
            final long address = mapper.map(0, MAX_FILE_SIZE, MAP_OR_CREATE);
            assertThrows(IllegalArgumentException.class, () -> mapper.unmap(lastRegion, address, 2L * REGION_SIZE));
            mapper.unmap(0, address, MAX_FILE_SIZE);
        }
    }

    @Test
    void fileCreatedAheadIsReusedWhenMappingAnEarlierFile() {
        final File baseFile = baseFile("reuse.map");
        try (final FileMapper mapper = readWrite(baseFile, false, 1, 3)) {
            final long address = mapper.map(position(REGIONS_PER_FILE), REGION_SIZE, MAP_OR_CREATE);
            assertNotEquals(NULL_ADDRESS, address);
            mapper.unmap(position(REGIONS_PER_FILE), address, REGION_SIZE);
            assertTrue(mapper.toString().contains("|openFiles=2|"), mapper.toString());
            //file 0 is new, file 1 is already open and reused when creating ahead
            writeRegions(mapper, 1);
            assertTrue(mapper.toString().contains("|openFiles=3|"), mapper.toString());
        }
    }

    @Test
    void readOnlyMapperMapsFileCreatedAfterFailedAttempt() {
        final File baseFile = baseFile("later.map");
        try (final FileMapper reader = readOnly(baseFile, 2)) {
            assertEquals(NULL_ADDRESS, reader.map(position(0), REGION_SIZE, MAP_OR_CREATE));
            assertEquals(NULL_ADDRESS, reader.map(position(0), REGION_SIZE, MAP_OR_CREATE));
            try (final FileMapper writer = readWrite(baseFile, false, 0, 2)) {
                writeRegions(writer, 1);
            }
            assertRegions(reader, 1);
        }
    }

    @Test
    void positionBeyondMaxFileIndexIsRejected() {
        try (final FileMapper mapper = readWrite(baseFile("max.map"), false, 0, 2)) {
            final long position = (Integer.MAX_VALUE + 1L) * MAX_FILE_SIZE;
            assertThrows(IllegalArgumentException.class, () -> mapper.map(position, REGION_SIZE, MAP_OR_CREATE));
        }
    }

    @Test
    void maxFileSizeNotMultipleOfRegionSizeIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> RollingFileMapper.forReadWrite(baseFile("invalid.map"),
                AccessMode.READ_WRITE, false, 0, REGION_SIZE + REGION_SIZE / 2, REGION_SIZE, false, 0, 2,
                FILE_INITIALISER));
    }

    @Test
    void invalidConfigurationIsRejected() {
        final File baseFile = baseFile("invalid.map");
        assertThrows(IllegalArgumentException.class, () -> RollingFileMapper.forReadWrite(baseFile,
                AccessMode.READ_WRITE, false, 0, REGION_SIZE / 2, REGION_SIZE, false, 0, 2, FILE_INITIALISER));
        assertThrows(IllegalArgumentException.class, () -> readWrite(baseFile, false, 2, 2),
                "filesToCreateAhead must be smaller than maxOpenFiles");
        assertThrows(IllegalArgumentException.class, () -> readWrite(baseFile, false, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> readWrite(baseFile, false, -1, 2));
    }

    @Test
    void closedMapperRejectsMappingAndClosesOnlyOnce() {
        final FileMapper mapper = readWrite(baseFile("closed.map"), false, 0, 2);
        writeRegions(mapper, 1);
        assertFalse(mapper.isClosed());
        mapper.close();
        assertTrue(mapper.isClosed());
        assertTrue(mapper.toString().contains("|openFiles=0|closed=true"), mapper.toString());
        mapper.close();
        assertThrows(IllegalStateException.class, () -> mapper.map(0, REGION_SIZE, MAP_OR_CREATE));
    }

    @Test
    void mapIfExistsCreatesNoFileNorFilesAhead() {
        final File baseFile = baseFile("exists.map");
        try (final FileMapper mapper = readWrite(baseFile, false, 1, 3)) {
            assertEquals(NULL_ADDRESS, mapper.map(position(0), REGION_SIZE, MAP_IF_EXISTS));
            assertFalse(baseFile("exists_0.map").exists(), "file not created");
            assertFalse(baseFile("exists_1.map").exists(), "file not created ahead");

            writeRegions(mapper, 1);
            assertTrue(baseFile("exists_1.map").isFile(), "file created ahead by mapping");
            final long address = mapper.map(position(REGIONS_PER_FILE), REGION_SIZE, MAP_IF_EXISTS);
            assertNotEquals(NULL_ADDRESS, address, "file created ahead exists");
            mapper.unmap(position(REGIONS_PER_FILE), address, REGION_SIZE);
            assertEquals(NULL_ADDRESS, mapper.map(position(2 * REGIONS_PER_FILE), REGION_SIZE,
                    MAP_IF_EXISTS));
            assertFalse(baseFile("exists_2.map").exists(), "file not created");
            assertFalse(baseFile("exists_3.map").exists(), "file not created ahead");
        }
    }

    @Test
    void mapIfExistsDoesNotExtendExpandableFile() {
        final File baseFile = baseFile("expand.map");
        try (final FileMapper mapper = readWrite(baseFile, true, 0, 2)) {
            writeRegions(mapper, 1);
            assertEquals(REGION_SIZE, baseFile("expand_0.map").length());
            assertEquals(NULL_ADDRESS, mapper.map(position(1), REGION_SIZE, MAP_IF_EXISTS));
            assertEquals(REGION_SIZE, baseFile("expand_0.map").length(), "file not extended");
        }
    }
}
