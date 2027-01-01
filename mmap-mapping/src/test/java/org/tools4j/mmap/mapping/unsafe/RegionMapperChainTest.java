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
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.tools4j.mmap.core.idle.Idler;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.DynamicMapping;
import org.tools4j.mmap.mapping.api.DynamicMutableMapping;
import org.tools4j.mmap.mapping.api.FileInitialiser;
import org.tools4j.mmap.mapping.api.RegionMetrics;
import org.tools4j.mmap.mapping.config.MappingStrategyConfig;
import org.tools4j.mmap.mapping.config.MappingStrategyConfigurator;
import org.tools4j.mmap.mapping.impl.DynamicMappingImpl;
import org.tools4j.mmap.mapping.impl.RegionMetricsImpl;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.tools4j.mmap.mapping.impl.Constants.REGION_SIZE_GRANULARITY;

/**
 * Unit test for the region mapper decorator chains assembled by {@link RegionMappers#create(FileMapper, RegionMetrics,
 * MappingStrategyConfig)}: every combination of sync/async mapping, sync/async unmapping, ring and LRU cache settings
 * writes and reads back data, and is assembled from the expected mappers.
 */
class RegionMapperChainTest {
    /** Idler parking for 1 ms, so that test runtimes don't keep a CPU busy */
    private static Idler parkingIdler() {
        return Idler.backoff(0, 0, 1_000_000, 1_000_000);
    }

    private static final int REGION_SIZE = (int) REGION_SIZE_GRANULARITY;
    private static final int REGIONS = 8;
    private static final RegionMetrics REGION_METRICS = new RegionMetricsImpl(REGION_SIZE, false, REGION_SIZE, false);

    @TempDir
    Path tempDir;

    static List<Arguments> strategies() {
        final List<Arguments> strategies = new ArrayList<>();
        for (final boolean asyncMapping : new boolean[]{false, true}) {
            for (final boolean asyncUnmapping : new boolean[]{false, true}) {
                for (final int cacheSize : new int[]{1, 4}) {
                    for (final int lruCacheSize : new int[]{0, 2}) {
                        for (final boolean deferUnmapping : new boolean[]{false, true}) {
                            strategies.add(Arguments.of(asyncMapping, asyncUnmapping, cacheSize, lruCacheSize,
                                    deferUnmapping));
                        }
                    }
                }
            }
        }
        return strategies;
    }

    private static MappingStrategyConfig strategy(final boolean asyncMapping,
                                                  final boolean asyncUnmapping,
                                                  final int cacheSize,
                                                  final int lruCacheSize,
                                                  final boolean deferUnmapping) {
        final MappingStrategyConfigurator config = MappingStrategyConfig.configure()
                .cacheSize(cacheSize)
                .lruCacheSize(lruCacheSize)
                .deferUnmapping(deferUnmapping)
                .asyncMapping(false)
                .asyncUnmapping(false);
        if (asyncMapping) {
            config.asyncMapping(cfg -> cfg.regionsToMapAhead(2)
                    .mappingRuntimeUsing(parkingIdler()));
        }
        if (asyncUnmapping) {
            config.asyncUnmapping(cfg -> cfg.unmappingRuntimeUsing(parkingIdler()));
        }
        return config.toImmutableConfig();
    }

    private static String expectedChainStart(final boolean asyncMapping,
                                             final boolean asyncUnmapping,
                                             final int cacheSize,
                                             final int lruCacheSize,
                                             final boolean deferUnmapping) {
        if (asyncMapping) {
            return "AsyncRegionMapper:";
        }
        if (lruCacheSize > 0) {
            return cacheSize > 1 ? "RingCacheRegionMapper:" : "LruCacheRegionMapper:";
        }
        final boolean cached = cacheSize > 1 || deferUnmapping;
        return cached ? "RingCacheRegionMapper:" : asyncUnmapping ? "SyncRegionMapperAsyncUnmapper:" :
                "SyncRegionMapper:";
    }

    private FileMapper fileMapper(final File file) {
        return new FixedSizeFileMapper(file, (long) REGIONS * REGION_SIZE, AccessMode.READ_WRITE, FileInitialiser.LAZY);
    }

    private static long valueFor(final int region) {
        return 0x7700_0000_0000_0000L | region;
    }

    @ParameterizedTest(name = "asyncMapping={0}, asyncUnmapping={1}, cacheSize={2}, lruCacheSize={3}, " +
            "deferUnmapping={4}")
    @MethodSource("strategies")
    void writeAndReadBack(final boolean asyncMapping,
                          final boolean asyncUnmapping,
                          final int cacheSize,
                          final int lruCacheSize,
                          final boolean deferUnmapping) {
        final File file = tempDir.resolve("chain.map").toFile();
        final MappingStrategyConfig config = strategy(asyncMapping, asyncUnmapping, cacheSize, lruCacheSize,
                deferUnmapping);
        final RegionMapper regionMapper = RegionMappers.create(fileMapper(file), REGION_METRICS, config);
        final String chain = regionMapper.toString();
        assertTrue(chain.startsWith(expectedChainStart(asyncMapping, asyncUnmapping, cacheSize, lruCacheSize,
                deferUnmapping)), chain);
        assertEquals(lruCacheSize > 0, chain.contains("LruCacheRegionMapper:"), chain);
        assertTrue(chain.contains(asyncUnmapping ? "SyncRegionMapperAsyncUnmapper:" : "SyncRegionMapper:"), chain);

        try (final DynamicMutableMapping mapping = new DynamicMappingImpl(regionMapper, true)) {
            for (int region = 0; region < REGIONS; region++) {
                assertTrue(mapping.moveTo((long) region * REGION_SIZE), "region " + region);
                mapping.buffer().putLong(8, valueFor(region));
            }
            for (int region = REGIONS - 1; region >= 0; region--) {
                assertTrue(mapping.moveTo((long) region * REGION_SIZE), "region " + region);
                assertEquals(valueFor(region), mapping.buffer().getLong(8), "region " + region);
            }
        }
        assertTrue(regionMapper.isClosed());

        final RegionMapper syncMapper = RegionMappers.create(fileMapper(file), REGION_METRICS,
                MappingStrategyConfig.getDefaultSync());
        try (final DynamicMapping mapping = new DynamicMappingImpl(syncMapper, true)) {
            for (int region = 0; region < REGIONS; region++) {
                assertTrue(mapping.moveTo((long) region * REGION_SIZE), "region " + region);
                assertEquals(valueFor(region), mapping.buffer().getLong(8), "reopened, region " + region);
            }
        }
    }

    /**
     * Every chain passes syncs of a dynamic mapping on to the file mapper, with the position of the region, also those
     * of a range across regions that are not mapped
     */
    @ParameterizedTest(name = "asyncMapping={0}, asyncUnmapping={1}, cacheSize={2}, lruCacheSize={3}, " +
            "deferUnmapping={4}")
    @MethodSource("strategies")
    void syncReachesFileMapperWithRegionPosition(final boolean asyncMapping,
                                                 final boolean asyncUnmapping,
                                                 final int cacheSize,
                                                 final int lruCacheSize,
                                                 final boolean deferUnmapping) {
        final List<String> syncs = new ArrayList<>();
        final FileMapper fileMapper = new SyncRecordingFileMapper(fileMapper(tempDir.resolve("chain-sync.map")
                .toFile()), syncs);
        final MappingStrategyConfig config = strategy(asyncMapping, asyncUnmapping, cacheSize, lruCacheSize,
                deferUnmapping);
        try (final DynamicMutableMapping mapping = new DynamicMappingImpl(
                RegionMappers.create(fileMapper, REGION_METRICS, config), true)) {
            for (int region = 0; region < REGIONS; region++) {
                final long position = (long) region * REGION_SIZE;
                assertTrue(mapping.moveTo(position + 16, 64), "region " + region);
                mapping.buffer().putLong(8, valueFor(region));
                mapping.sync();
                mapping.sync(position + 24, Long.BYTES);
                mapping.sync(position + 24, 0);
                assertEquals(List.of(position + "@" + mapping.address() + "+64",
                        position + "@" + (mapping.address() + 8) + "+8"), syncs, "region " + region);
                syncs.clear();
            }
            //every region, the last through the mapping, the others through caches or temporary mappings
            mapping.sync(8, (long) REGIONS * REGION_SIZE - 16);
            final List<String> expected = new ArrayList<>();
            for (int region = 0; region < REGIONS; region++) {
                final int length = region == 0 || region == REGIONS - 1 ? REGION_SIZE - 8 : REGION_SIZE;
                expected.add((long) region * REGION_SIZE + "+" + length);
            }
            assertEquals(expected, positionsAndLengths(syncs));
            assertEquals((REGIONS - 1L) * REGION_SIZE + 16, mapping.position(), "position kept");

            //to the end of the file
            syncs.clear();
            mapping.sync(8);
            expected.set(REGIONS - 1, (REGIONS - 1L) * REGION_SIZE + "+" + REGION_SIZE);
            assertEquals(expected, positionsAndLengths(syncs));
        }
    }

    /**
     * A range reaching into the overlap of a region is synced region by region, each region without its overlap, and
     * the mapping of the last region of a rolling file ends at the end of the file
     */
    @Test
    void syncOfRollingFileIsRegionByRegion() {
        final long maxFileSize = 2L * REGION_SIZE;
        final List<String> syncs = new ArrayList<>();
        final FileMapper fileMapper = new SyncRecordingFileMapper(RollingFileMapper.forReadWrite(
                tempDir.resolve("chain-rolling.map").toFile(), AccessMode.READ_WRITE, false, 0, maxFileSize,
                REGION_SIZE, false, 0, 4, FileInitialiser.LAZY), syncs);
        final RegionMetrics metrics = new RegionMetricsImpl(REGION_SIZE, true, maxFileSize, false);
        try (final DynamicMutableMapping mapping = new DynamicMappingImpl(RegionMappers.create(fileMapper, metrics,
                MappingStrategyConfig.getDefaultSync()), true)) {
            assertTrue(mapping.moveTo(REGION_SIZE - 8, 16));
            mapping.buffer().putLong(0, valueFor(1));
            mapping.buffer().putLong(8, valueFor(2));//next region, through the overlap
            assertEquals(8, mapping.maxLengthAtPosition(maxFileSize - 8), "last region ends at the end of file 0");
            assertTrue(mapping.moveTo(maxFileSize + REGION_SIZE));//other region, in file 1

            mapping.sync(REGION_SIZE - 8, 16);
            assertEquals(List.of("0+8", REGION_SIZE + "+8"), positionsAndLengths(syncs));

            syncs.clear();
            mapping.sync(0);
            final List<String> expected = new ArrayList<>();
            for (long region = 0; region < 4; region++) {
                expected.add(region * REGION_SIZE + "+" + REGION_SIZE);
            }
            assertEquals(expected, positionsAndLengths(syncs), "to the end, every region without its overlap");
        }
    }

    /**
     * Syncing continues after the end of an existing rolling file at the start of the next one, and ends at a missing
     * rolling file
     */
    @Test
    void syncContinuesAtNextRollingFileAndEndsAtMissingFile() {
        final long maxFileSize = 4L * REGION_SIZE;
        final List<String> syncs = new ArrayList<>();
        final FileMapper fileMapper = new SyncRecordingFileMapper(RollingFileMapper.forReadWrite(
                tempDir.resolve("chain-gap.map").toFile(), AccessMode.READ_WRITE, true, REGION_SIZE, maxFileSize,
                REGION_SIZE, false, 0, 4, FileInitialiser.LAZY), syncs);
        try (final DynamicMutableMapping mapping = new DynamicMappingImpl(RegionMappers.create(fileMapper,
                new RegionMetricsImpl(REGION_SIZE, false, REGION_SIZE, false), MappingStrategyConfig.getDefaultSync()),
                true)) {
            //one region in files 0 and 1, none in file 2, one in file 3
            for (final long position : new long[]{0, maxFileSize, 3 * maxFileSize}) {
                assertTrue(mapping.moveTo(position));
                mapping.buffer().putLong(0, valueFor((int) (position / REGION_SIZE)));
            }
            mapping.sync(0);
            assertEquals(List.of("0+" + REGION_SIZE, maxFileSize + "+" + REGION_SIZE), positionsAndLengths(syncs));
            syncs.clear();
            mapping.sync(8, 4 * maxFileSize);
            assertEquals(List.of("0+" + (REGION_SIZE - 8), maxFileSize + "+" + REGION_SIZE),
                    positionsAndLengths(syncs), "explicit range");
        }
    }

    /** Returns the recorded syncs as position+length, without the address */
    private static List<String> positionsAndLengths(final List<String> syncs) {
        final List<String> result = new ArrayList<>();
        for (final String sync : syncs) {
            result.add(sync.substring(0, sync.indexOf('@')) + sync.substring(sync.indexOf('+')));
        }
        return result;
    }

    /** Delegates to a file mapper, recording syncs as position@address+length */
    private record SyncRecordingFileMapper(FileMapper fileMapper, List<String> syncs) implements FileMapper {
        @Override
        public AccessMode accessMode() {
            return fileMapper.accessMode();
        }

        @Override
        public File file() {
            return fileMapper.file();
        }

        @Override
        public long map(final long position, final long length, final MappingMode mode) {
            return fileMapper.map(position, length, mode);
        }

        @Override
        public long mappingLimit() {
            return fileMapper.mappingLimit();
        }

        @Override
        public boolean continuousAcrossFiles() {
            return fileMapper.continuousAcrossFiles();
        }

        @Override
        public void unmap(final long position, final long address, final long length) {
            fileMapper.unmap(position, address, length);
        }

        @Override
        public void sync(final long position, final long address, final int offset, final int length) {
            fileMapper.sync(position, address, offset, length);
            syncs.add(position + "@" + (address + offset) + "+" + length);
        }

        @Override
        public long syncCount() {
            return fileMapper.syncCount();
        }

        @Override
        public long nextFilePosition(final long position) {
            return fileMapper.nextFilePosition(position);
        }

        @Override
        public boolean isClosed() {
            return fileMapper.isClosed();
        }

        @Override
        public void close() {
            fileMapper.close();
        }
    }

    /**
     * Every chain with overlap: values written across region ends are read back through the next region, and the
     * mapping of the last region of the file ends at the end of the file.
     */
    @ParameterizedTest(name = "asyncMapping={0}, asyncUnmapping={1}, cacheSize={2}, lruCacheSize={3}, " +
            "deferUnmapping={4}")
    @MethodSource("strategies")
    void writeAcrossRegionEndsAndReadBackWithOverlap(final boolean asyncMapping,
                                                     final boolean asyncUnmapping,
                                                     final int cacheSize,
                                                     final int lruCacheSize,
                                                     final boolean deferUnmapping) {
        final File file = tempDir.resolve("chain-overlap.map").toFile();
        final RegionMetrics metrics = new RegionMetricsImpl(REGION_SIZE, true, (long) REGIONS * REGION_SIZE, false);
        final MappingStrategyConfig config = strategy(asyncMapping, asyncUnmapping, cacheSize, lruCacheSize,
                deferUnmapping);
        try (final DynamicMutableMapping mapping = new DynamicMappingImpl(
                RegionMappers.create(fileMapper(file), metrics, config), true)) {
            for (int region = 1; region < REGIONS; region++) {
                assertTrue(mapping.moveTo((long) region * REGION_SIZE - Integer.BYTES, Long.BYTES), "region " + region);
                mapping.buffer().putLong(0, valueFor(region));
            }
            final long lastPosition = (long) REGIONS * REGION_SIZE - Integer.BYTES;
            final int safeLength = mapping.safeLength(Integer.BYTES);
            assertThrows(IllegalArgumentException.class, () -> mapping.moveTo(lastPosition, safeLength),
                    "beyond the end of the file");
            assertTrue(mapping.moveTo((REGIONS - 1L) * REGION_SIZE, DynamicMapping.STRETCH_LENGTH));
            assertEquals(REGION_SIZE, mapping.length(), "last region without overlap");
            for (int region = REGIONS - 1; region >= 1; region--) {
                assertTrue(mapping.moveTo((long) region * REGION_SIZE, Integer.BYTES), "region " + region);
                assertEquals((int) (valueFor(region) >>> Integer.SIZE), mapping.buffer().getInt(0),
                        "next region, region " + region);
                assertTrue(mapping.moveTo((long) region * REGION_SIZE - Integer.BYTES, Long.BYTES), "region " + region);
                assertEquals(valueFor(region), mapping.buffer().getLong(0), "region " + region);
            }
        }
        assertEquals((long) REGIONS * REGION_SIZE, file.length());
    }
}
