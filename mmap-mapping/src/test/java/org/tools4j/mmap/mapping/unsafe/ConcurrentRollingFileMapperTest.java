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
import org.tools4j.mmap.core.unsafe.FileMappings;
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
import java.util.Arrays;
import java.util.Queue;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicIntegerArray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_ADDRESS;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_POSITION;
import static org.tools4j.mmap.mapping.impl.Constants.REGION_SIZE_GRANULARITY;
import static org.tools4j.mmap.mapping.unsafe.MappingMode.MAP_IF_EXISTS;
import static org.tools4j.mmap.mapping.unsafe.MappingMode.MAP_OR_CREATE;

/**
 * Unit test for {@link ConcurrentRollingFileMapper}: rolling over files, creating files ahead, unmapping (also for
 * regions of evicted files), owner and sibling per-thread file mapper semantics, and concurrent mapping via owner and sibling.
 */
class ConcurrentRollingFileMapperTest {
    private static final long MAX_WAIT_MILLIS = 10_000;
    /** Maps per thread of the concurrent test */
    private static final int ITERATIONS = 5_000;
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

    private static ConcurrentRollingFileMapper.PerThreadFileMapper readWrite(final File baseFile,
                                                                  final int filesToCreateAhead,
                                                                  final int maxOpenFiles) {
        return (ConcurrentRollingFileMapper.PerThreadFileMapper) ConcurrentRollingFileMapper.forReadWrite(baseFile,
                AccessMode.READ_WRITE, false, 0, MAX_FILE_SIZE, REGION_SIZE, false, filesToCreateAhead, maxOpenFiles,
                FILE_INITIALISER);
    }

    private static long filePosition(final int fileIndex) {
        return fileIndex * MAX_FILE_SIZE;
    }

    private static long regionPosition(final int region) {
        return (long) region * REGION_SIZE;
    }

    private static long valueFor(final int region) {
        return 0x1234_5678_0000_0000L + region;
    }

    private static void writeRegion(final FileMapper mapper, final int region, final int slot) {
        final long address = mapper.map(regionPosition(region), REGION_SIZE, MAP_OR_CREATE);
        assertNotEquals(NULL_ADDRESS, address, "region " + region);
        TestBuffers.wrap(address, REGION_SIZE).putLong(slot * Long.BYTES, valueFor(region));
        mapper.unmap(regionPosition(region), address, REGION_SIZE);
    }

    private static long readRegion(final FileMapper mapper, final int region, final int slot) {
        final long address = mapper.map(regionPosition(region), REGION_SIZE, MAP_OR_CREATE);
        assertNotEquals(NULL_ADDRESS, address, "region " + region);
        try {
            return TestBuffers.wrap(address, REGION_SIZE).getLong(slot * Long.BYTES);
        } finally {
            mapper.unmap(regionPosition(region), address, REGION_SIZE);
        }
    }

    /**
     * With mirror mapping, the window of the last region of a file continues with the next file, also mapped by a
     * sibling, each per-thread file mapper holding both files while mapping; syncing across the file end syncs both.
     */
    @Test
    void mirrorWindowContinuesInNextFile() {
        assumeTrue(ContiguousMappings.support(false) == ContiguousMappingSupport.SUPPORTED, "mirror mapping");
        final File baseFile = baseFile("mirror.map");
        final int windowSize = 2 * REGION_SIZE;
        final int fileEnd = REGION_SIZE - Integer.BYTES;
        try (final FileMapper owner = ConcurrentRollingFileMapper.forReadWrite(baseFile, AccessMode.READ_WRITE, false,
                0, MAX_FILE_SIZE, REGION_SIZE, true, 0, 4, FILE_INITIALISER);
             final FileMapper reader = ConcurrentRollingFileMapper.forReadOnly(baseFile, MAX_FILE_SIZE, REGION_SIZE,
                     true, 4, FILE_INITIALISER)) {
            final FileMapper sibling = FileMappers.forThread(owner);
            assertTrue(sibling.continuousAcrossFiles(), "sibling");
            for (int fileIndex = 0; fileIndex < 3; fileIndex++) {
                final FileMapper mapper = fileIndex % 2 == 0 ? owner : sibling;
                final long lastRegion = filePosition(fileIndex) + regionPosition(REGIONS_PER_FILE - 1);
                assertEquals(NULL_ADDRESS, reader.map(lastRegion, windowSize, MAP_IF_EXISTS), "file " + fileIndex);
                final long address = mapper.map(lastRegion, windowSize, MAP_OR_CREATE);
                assertNotEquals(NULL_ADDRESS, address, "file " + fileIndex);
                TestBuffers.wrap(address, windowSize).putLong(fileEnd, valueFor(fileIndex));
                final long syncs = mapper.syncCount();
                mapper.sync(lastRegion, address, fileEnd, Long.BYTES);
                assertEquals(syncs + 2, mapper.syncCount(), "both files synced, file " + fileIndex);
                mapper.unmap(lastRegion, address, windowSize);
            }
            for (int fileIndex = 2; fileIndex >= 0; fileIndex--) {
                final long lastRegion = filePosition(fileIndex) + regionPosition(REGIONS_PER_FILE - 1);
                final long read = reader.map(lastRegion, windowSize, MAP_IF_EXISTS);
                assertNotEquals(NULL_ADDRESS, read, "file " + fileIndex);
                assertEquals(valueFor(fileIndex), TestBuffers.wrap(read, windowSize).getLong(fileEnd),
                        "across the end of file " + fileIndex);
                reader.unmap(lastRegion, read, windowSize);
            }
        }
    }

    /**
     * A writer not mirror mapping creates the next file up to a region when mapping the last region of a file, so
     * that a reader mirror mapping finds the window before the writer rolls to the next file.
     */
    @ParameterizedTest(name = "expandFile={0}, maxOpenFiles={1}")
    @CsvSource({"false, 2", "true, 2", "false, 4", "true, 4"})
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
            writer = ConcurrentRollingFileMapper.forReadWrite(baseFile, AccessMode.READ_WRITE, expandFile, 0,
                    MAX_FILE_SIZE, REGION_SIZE, true, 0, maxOpenFiles, FILE_INITIALISER);
        } finally {
            System.clearProperty(MappingConfigurations.MIRROR_MAPPING_PROPERTY);
        }
        try (writer;
             final FileMapper reader = ConcurrentRollingFileMapper.forReadOnly(baseFile, MAX_FILE_SIZE, REGION_SIZE, true, 4,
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
        final long lastRegion = regionPosition(REGIONS_PER_FILE - 1);
        try (final FileMapper mapper = ConcurrentRollingFileMapper.forReadWrite(baseFile("allocation.map"),
                AccessMode.READ_WRITE, false, 0, MAX_FILE_SIZE, REGION_SIZE, true, 0, 4, FILE_INITIALISER)) {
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

    /** A mirror mapping per-thread file mapper beyond those the max open files allow fails, saying how to resolve it */
    @Test
    void mirrorMappingRejectsSiblingBeyondMaxOpenFiles() {
        assumeTrue(ContiguousMappings.support(false) == ContiguousMappingSupport.SUPPORTED, "mirror mapping");
        try (final FileMapper owner = ConcurrentRollingFileMapper.forReadWrite(baseFile("siblings.map"),
                AccessMode.READ_WRITE, false, 0, MAX_FILE_SIZE, REGION_SIZE, true, 0, 4, FILE_INITIALISER)) {
            assertTrue(FileMappers.forThread(owner).continuousAcrossFiles(), "sibling within max open files");
            final IllegalStateException e = assertThrows(IllegalStateException.class,
                    () -> FileMappers.forThread(owner));
            assertTrue(e.getMessage().contains("needs at least 6 open files"), e.getMessage());
            assertTrue(e.getMessage().contains("maxOpenFiles is 4"), e.getMessage());
        }
    }

    @Test
    void writesRollOverFilesAndCanBeReadBackAfterEviction() {
        final int regions = 3 * REGIONS_PER_FILE;
        try (final ConcurrentRollingFileMapper.PerThreadFileMapper mapper = readWrite(baseFile("data.map"), 0, 2)) {
            assertEquals(AccessMode.READ_WRITE, mapper.accessMode());
            for (int region = 0; region < regions; region++) {
                writeRegion(mapper, region, 0);
            }
            assertEquals(2, mapper.openFiles());
            for (int region = 0; region < regions; region++) {
                assertEquals(valueFor(region), readRegion(mapper, region, 0), "region " + region);
            }
            assertEquals(2, mapper.openFiles());
        }
        for (int fileIndex = 0; fileIndex < 3; fileIndex++) {
            assertEquals(MAX_FILE_SIZE, baseFile("data_" + fileIndex + ".map").length());
        }
        assertFalse(baseFile("data_3.map").exists());
    }

    @Test
    void filesAreCreatedAhead() {
        try (final ConcurrentRollingFileMapper.PerThreadFileMapper mapper = readWrite(baseFile("ahead.map"), 2, 3)) {
            writeRegion(mapper, 0, 0);
            assertTrue(baseFile("ahead_0.map").isFile());
            assertTrue(baseFile("ahead_1.map").isFile());
            assertTrue(baseFile("ahead_2.map").isFile());
            assertFalse(baseFile("ahead_3.map").exists());
            assertEquals(3, mapper.openFiles());
        }
    }

    @Test
    void readOnlyDoesNotMapMissingFile() {
        try (final FileMapper writer = readWrite(baseFile("ro.map"), 0, 2)) {
            writeRegion(writer, 0, 0);
        }
        try (final FileMapper reader = ConcurrentRollingFileMapper.forReadOnly(baseFile("ro.map"), MAX_FILE_SIZE,
                REGION_SIZE, false, 2, FILE_INITIALISER)) {
            assertEquals(AccessMode.READ_ONLY, reader.accessMode());
            assertEquals(valueFor(0), readRegion(reader, 0, 0));
            assertEquals(NULL_ADDRESS, reader.map(filePosition(1), REGION_SIZE, MAP_OR_CREATE));
            assertFalse(baseFile("ro_1.map").exists());
        }
    }

    @Test
    void negativePositionIsNotMappedAndMappingMustLieWithinOneFile() {
        try (final FileMapper mapper = readWrite(baseFile("args.map"), 0, 2)) {
            final long lastRegion = MAX_FILE_SIZE - REGION_SIZE;
            assertEquals(NULL_ADDRESS, mapper.map(-1, REGION_SIZE, MAP_OR_CREATE));
            assertThrows(IllegalArgumentException.class, () -> mapper.map(lastRegion, 2L * REGION_SIZE, MAP_OR_CREATE));
            assertThrows(IllegalArgumentException.class, () -> mapper.map(0, 0, MAP_OR_CREATE));
            assertThrows(IllegalArgumentException.class, () -> mapper.unmap(lastRegion, 1, 2L * REGION_SIZE));
        }
    }

    @Test
    void unmapReleasesMappingOfOpenFile() {
        try (final FileMapper mapper = readWrite(baseFile("open.map"), 0, 2)) {
            final long address = mapper.map(filePosition(0), REGION_SIZE, MAP_OR_CREATE);
            final Path file0 = OsMappings.realPath(baseFile("open_0.map"));
            assertTrue(OsMappings.isMapped(file0));
            mapper.unmap(filePosition(0), address, REGION_SIZE);
            assertFalse(OsMappings.isMapped(file0));
        }
    }

    @Test
    void unmapReleasesMappingOfAlreadyClosedFile() {
        try (final ConcurrentRollingFileMapper.PerThreadFileMapper mapper = readWrite(baseFile("evicted.map"), 0, 2)) {
            final long address0 = mapper.map(filePosition(0), REGION_SIZE, MAP_OR_CREATE);
            final Path file0 = OsMappings.realPath(baseFile("evicted_0.map"));
            final long address1 = mapper.map(filePosition(1), REGION_SIZE, MAP_OR_CREATE);
            final long address2 = mapper.map(filePosition(2), REGION_SIZE, MAP_OR_CREATE);//evicts file 0
            assertEquals(2, mapper.openFiles());
            assertTrue(OsMappings.isMapped(file0), "mapping outlives closing its file");
            mapper.unmap(filePosition(0), address0, REGION_SIZE);
            assertFalse(OsMappings.isMapped(file0), "region of closed file must still be unmapped");
            mapper.unmap(filePosition(1), address1, REGION_SIZE);
            mapper.unmap(filePosition(2), address2, REGION_SIZE);
        }
    }

    @Test
    void syncOpensEvictedFileOfMappingAgain() throws IOException {
        try (final ConcurrentRollingFileMapper.PerThreadFileMapper mapper = readWrite(baseFile("sync.map"), 0, 2)) {
            final long address0 = mapper.map(filePosition(0), REGION_SIZE, MAP_OR_CREATE);
            final long address1 = mapper.map(filePosition(1), REGION_SIZE, MAP_OR_CREATE);
            final long address2 = mapper.map(filePosition(2), REGION_SIZE, MAP_OR_CREATE);//evicts file 0
            TestBuffers.wrap(address0, REGION_SIZE).putLong(8, valueFor(0));
            mapper.sync(filePosition(0), address0, 0, REGION_SIZE);
            assertEquals(2, mapper.openFiles());
            mapper.unmap(filePosition(0), address0, REGION_SIZE);
            mapper.unmap(filePosition(1), address1, REGION_SIZE);
            mapper.unmap(filePosition(2), address2, REGION_SIZE);
            mapper.close();
            assertThrows(IllegalStateException.class, () -> mapper.sync(filePosition(0), address0, 0, REGION_SIZE));
        }
        final byte[] file0 = Files.readAllBytes(baseFile("sync_0.map").toPath());
        assertEquals(valueFor(0), ByteBuffer.wrap(file0).order(ByteOrder.LITTLE_ENDIAN).getLong(8));
    }

    @Test
    void syncOfPositionWithoutFileThrowsAndCreatesNoFile() {
        try (final ConcurrentRollingFileMapper.PerThreadFileMapper mapper = readWrite(baseFile("sync-missing.map"), 0,
                2)) {
            final long address = mapper.map(filePosition(0), REGION_SIZE, MAP_OR_CREATE);
            assertThrows(IllegalStateException.class, () -> mapper.sync(filePosition(3), address, 0, REGION_SIZE));
            assertFalse(baseFile("sync-missing_3.map").exists());
            assertEquals(1, mapper.openFiles());
            mapper.unmap(filePosition(0), address, REGION_SIZE);
        }
    }

    @Test
    void nextFilePositionIsStartOfNextFileIfFileExistsAndCreatesNoFile() {
        try (final ConcurrentRollingFileMapper.PerThreadFileMapper mapper = readWrite(baseFile("next.map"), 0, 2)) {
            final long address0 = mapper.map(filePosition(0), REGION_SIZE, MAP_OR_CREATE);
            final long address2 = mapper.map(filePosition(2), REGION_SIZE, MAP_OR_CREATE);
            final long address3 = mapper.map(filePosition(3), REGION_SIZE, MAP_OR_CREATE);//evicts file 0
            assertEquals(filePosition(1), mapper.nextFilePosition(filePosition(0) + REGION_SIZE),
                    "file 0 evicted, exists");
            assertEquals(filePosition(3), mapper.nextFilePosition(filePosition(2) + REGION_SIZE), "file 2 open");
            assertEquals(NULL_POSITION, mapper.nextFilePosition(filePosition(1)), "file 1 missing");
            assertFalse(baseFile("next_1.map").exists());
            mapper.unmap(filePosition(0), address0, REGION_SIZE);
            mapper.unmap(filePosition(2), address2, REGION_SIZE);
            mapper.unmap(filePosition(3), address3, REGION_SIZE);
            mapper.close();
            assertThrows(IllegalStateException.class, () -> mapper.nextFilePosition(filePosition(0)));
        }
    }

    @Test
    void siblingSharesFilesAndIsReleasedWithOwner() {
        final FileMapper owner = readWrite(baseFile("sibling.map"), 0, 2);
        final FileMapper sibling = FileMappers.forThread(owner);
        assertNotSame(owner, sibling);
        assertEquals(owner.accessMode(), sibling.accessMode());
        writeRegion(owner, 0, 0);
        assertEquals(valueFor(0), readRegion(sibling, 0, 0));
        writeRegion(sibling, 1, 1);
        assertEquals(valueFor(1), readRegion(owner, 1, 1));

        final long address = sibling.map(regionPosition(0), REGION_SIZE, MAP_OR_CREATE);
        owner.close();
        assertTrue(owner.isClosed());
        assertTrue(sibling.isClosed());
        assertThrows(IllegalStateException.class, () -> sibling.map(regionPosition(0), REGION_SIZE, MAP_OR_CREATE));
        assertThrows(IllegalStateException.class, () -> FileMappers.forThread(owner));
        assertThrows(IllegalStateException.class, () -> sibling.unmap(regionPosition(0), address, REGION_SIZE));
        FileMappings.unmap(address, REGION_SIZE);
        owner.close();//idempotent
    }

    @Test
    void closingSiblingReleasesOnlySibling() {
        try (final FileMapper owner = readWrite(baseFile("release.map"), 0, 2)) {
            final FileMapper sibling = FileMappers.forThread(owner);
            writeRegion(sibling, 0, 0);
            sibling.close();
            assertTrue(sibling.isClosed());
            assertFalse(owner.isClosed());
            assertThrows(IllegalStateException.class, () -> sibling.map(regionPosition(0), REGION_SIZE, MAP_OR_CREATE));
            assertEquals(valueFor(0), readRegion(owner, 0, 0));
            //released borrower slot can be reused
            final FileMapper another = FileMappers.forThread(owner);
            assertEquals(valueFor(0), readRegion(another, 0, 0));
        }
    }

    @Test
    void atMostMaxOpenFilesPerThreadFileMappers() {
        try (final FileMapper owner = readWrite(baseFile("limit.map"), 0, 2)) {
            FileMappers.forThread(owner);
            assertThrows(IllegalStateException.class, () -> FileMappers.forThread(owner));
        }
    }

    /**
     * Owner and sibling map random regions concurrently, from more files than can be open at a time, so that files are
     * evicted while the other thread still has regions of it mapped. Each thread writes its own slot in every region it
     * maps, and checks that the other thread's slot is either still unset or holds the expected value.
     */
    @ParameterizedTest(name = "maxOpenFiles={0}")
    @ValueSource(ints = {2, 3})
    void ownerAndSiblingMapConcurrently(final int maxOpenFiles) throws Exception {
        final int regions = 6 * REGIONS_PER_FILE;
        final long seed = System.nanoTime();
        final File baseFile = baseFile("concurrent.map");
        final Queue<Throwable> failures = new ConcurrentLinkedQueue<>();
        final AtomicIntegerArray progress = new AtomicIntegerArray(2);
        final AtomicBoolean stop = new AtomicBoolean();
        try (final FileMapper owner = readWrite(baseFile, 0, maxOpenFiles)) {
            final FileMapper[] mappers = {owner, FileMappers.forThread(owner)};
            final CyclicBarrier start = new CyclicBarrier(mappers.length);
            final Thread[] threads = new Thread[mappers.length];
            for (int t = 0; t < threads.length; t++) {
                final int slot = t;
                threads[t] = new Thread(() -> {
                    final Random random = new Random(seed + slot);
                    final FileMapper mapper = mappers[slot];
                    try {
                        start.await(MAX_WAIT_MILLIS, TimeUnit.MILLISECONDS);
                        for (int i = 0; i < ITERATIONS && !stop.get(); i++) {
                            progress.lazySet(slot, i);
                            final int region = random.nextInt(regions);
                            final long address = mapper.map(regionPosition(region), REGION_SIZE, MAP_OR_CREATE);
                            assertNotEquals(NULL_ADDRESS, address, "region " + region);
                            final MutableMemoryBuffer buffer = TestBuffers.wrap(address, REGION_SIZE);
                            buffer.putLongVolatile(slot * Long.BYTES, valueFor(region));
                            final long other = buffer.getLongVolatile((1 - slot) * Long.BYTES);
                            if (other != 0 && other != valueFor(region)) {
                                throw new AssertionError("region " + region + ": unexpected value " + other);
                            }
                            mapper.unmap(regionPosition(region), address, REGION_SIZE);
                        }
                    } catch (final Throwable e) {
                        failures.add(e);
                        start.reset();
                    }
                }, "mapper-" + t);
                threads[t].start();
            }
            awaitOrStop(threads, progress, stop);
            if (!failures.isEmpty()) {
                final AssertionError error = new AssertionError(failures.size() + " failures, seed=" + seed,
                        failures.peek());
                failures.stream().skip(1).forEach(error::addSuppressed);
                throw error;
            }
            for (int region = 0; region < regions; region++) {
                for (int slot = 0; slot < mappers.length; slot++) {
                    final long value = readRegion(owner, region, slot);
                    assertTrue(value == 0 || value == valueFor(region), "region " + region + ", slot " + slot);
                }
            }
        }
    }

    /**
     * Waits for the threads until a deadline shared by all, as runners may be oversubscribed; on timeout, stops them
     * and fails with the iterations each completed and the stack of each still running, telling a slow runner from a
     * thread that hangs
     */
    private static void awaitOrStop(final Thread[] threads,
                                    final AtomicIntegerArray progress,
                                    final AtomicBoolean stop) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(MAX_WAIT_MILLIS);
        for (final Thread thread : threads) {
            thread.join(Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
        }
        if (Arrays.stream(threads).noneMatch(Thread::isAlive)) {
            return;
        }
        final StringBuilder message = new StringBuilder("Not done after " + MAX_WAIT_MILLIS + " ms:");
        for (int t = 0; t < threads.length; t++) {
            message.append(' ').append(threads[t].getName()).append(" at iteration ").append(progress.get(t))
                    .append(" of ").append(ITERATIONS).append(threads[t].isAlive() ? ", running" : ", done");
        }
        for (final Thread thread : threads) {
            if (thread.isAlive()) {
                message.append(System.lineSeparator()).append(thread.getName()).append(':');
                for (final StackTraceElement element : thread.getStackTrace()) {
                    message.append(System.lineSeparator()).append("    at ").append(element);
                }
            }
        }
        stop.set(true);
        for (final Thread thread : threads) {
            thread.join(MAX_WAIT_MILLIS);
        }
        fail(message.toString());
    }

    @Test
    void expandableFilesGrowOnDemand() {
        final File baseFile = baseFile("grow.map");
        try (final FileMapper mapper = ConcurrentRollingFileMapper.forReadWrite(baseFile, AccessMode.READ_WRITE,
                true, 0, MAX_FILE_SIZE, REGION_SIZE, false, 0, 2, FILE_INITIALISER)) {
            writeRegion(mapper, 0, 0);
            assertEquals(REGION_SIZE, baseFile("grow_0.map").length());
            writeRegion(mapper, REGIONS_PER_FILE + 1, 0);
            assertEquals(MAX_FILE_SIZE, baseFile("grow_1.map").length());
            assertEquals(valueFor(0), readRegion(mapper, 0, 0));
        }
    }

    @Test
    void positionBeyondMaxFileIndexIsRejected() {
        try (final FileMapper mapper = readWrite(baseFile("max.map"), 0, 2)) {
            final long position = (Integer.MAX_VALUE + 1L) * MAX_FILE_SIZE;
            assertThrows(IllegalArgumentException.class, () -> mapper.map(position, REGION_SIZE, MAP_OR_CREATE));
        }
    }

    @Test
    void invalidConfigurationIsRejected() {
        final File baseFile = baseFile("invalid.map");
        assertThrows(IllegalArgumentException.class, () -> ConcurrentRollingFileMapper.forReadWrite(baseFile,
                AccessMode.READ_WRITE, false, 0, REGION_SIZE + REGION_SIZE / 2, REGION_SIZE, false, 0, 2,
                FILE_INITIALISER));
        assertThrows(IllegalArgumentException.class, () -> readWrite(baseFile, 2, 2),
                "filesToCreateAhead must be smaller than maxOpenFiles");
    }

    @Test
    void mapIfExistsCreatesNoFileNorFilesAhead() {
        try (final ConcurrentRollingFileMapper.PerThreadFileMapper mapper = readWrite(baseFile("exists.map"), 1, 3)) {
            assertEquals(NULL_ADDRESS, mapper.map(filePosition(0), REGION_SIZE, MAP_IF_EXISTS));
            assertFalse(baseFile("exists_0.map").exists(), "file not created");
            assertFalse(baseFile("exists_1.map").exists(), "file not created ahead");

            writeRegion(mapper, 0, 0);
            assertTrue(baseFile("exists_1.map").isFile(), "file created ahead by mapping");
            final long address = mapper.map(filePosition(1), REGION_SIZE, MAP_IF_EXISTS);
            assertNotEquals(NULL_ADDRESS, address, "file created ahead exists");
            mapper.unmap(filePosition(1), address, REGION_SIZE);
            assertEquals(NULL_ADDRESS, mapper.map(filePosition(2), REGION_SIZE, MAP_IF_EXISTS));
            assertFalse(baseFile("exists_2.map").exists(), "file not created");
            assertFalse(baseFile("exists_3.map").exists(), "file not created ahead");
        }
    }
}
