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
package org.tools4j.mmap.perf.jmh;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;
import org.tools4j.mmap.core.base.LifecycleListener;
import org.tools4j.mmap.core.idle.Idler;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.AsyncRuntimeInstances;
import org.tools4j.mmap.mapping.api.DynamicMapping;
import org.tools4j.mmap.mapping.api.RegionMetrics;
import org.tools4j.mmap.mapping.config.MappingConfig;
import org.tools4j.mmap.mapping.impl.DynamicMappingImpl;
import org.tools4j.mmap.mapping.impl.RegionMetricsImpl;
import org.tools4j.mmap.mapping.unsafe.FileMappers;
import org.tools4j.mmap.mapping.unsafe.RegionMapper;
import org.tools4j.mmap.mapping.unsafe.RegionMappers;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * The cost of a dynamic mapping moving to the next region while the async region mapper maps the regions ahead on
 * its own thread, as the queue's appenders and pollers do, with some work between crossings so that the mapping
 * thread keeps up; {@code work} alone is the baseline to subtract. The mapper's statistics are printed at the end of
 * each trial: crossings served by a region mapped ahead (async), mapped by the moving thread (sync), and requests
 * rejected because the slot was still busy.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.SampleTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 2)
@Fork(value = 2, jvmArgsAppend = "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED")
public class AsyncRegionCrossingBenchmark {
    private static final int REGION_SIZE = 64 * 1024;
    private static final int REGIONS = 1024;//64 MB, crossed in turn
    private static final RegionMetrics REGION_METRICS = new RegionMetricsImpl(REGION_SIZE, false,
            (long) REGION_SIZE * REGIONS, false);
    private static final int CACHE_SIZE = 8;
    private static final int REGIONS_TO_MAP_AHEAD = 4;
    private static final int UNMAP_CACHE_SIZE = 32;

    /** Blackhole tokens of work between crossings, giving the mapping thread time to map the next regions */
    @Param({"2000", "5000"})
    public int work;

    private Path directory;
    private RegionMapper regionMapper;
    private DynamicMapping mapping;
    private int region;

    @Setup(Level.Trial)
    public void setup() throws IOException {
        directory = Files.createTempDirectory("async-region-crossing");
        final File file = directory.resolve("async-region.map").toFile();
        final MappingConfig config = MappingConfig.configure()
                .regionSize(REGION_SIZE)
                .overlap(false)
                .maxFileSize((long) REGION_SIZE * REGIONS)
                .expandFile(false)
                .rollFiles(false)
                .toImmutableConfig();
        regionMapper = RegionMappers.createAsyncRegionMapper(
                FileMappers.create(file, AccessMode.READ_WRITE, config), REGION_METRICS, CACHE_SIZE, 0, true,
                AsyncRuntimeInstances.newMappingRuntime(Idler.busySpin(), true), REGIONS_TO_MAP_AHEAD, 0,
                AsyncRuntimeInstances.newUnmappingRuntime(Idler.busySpin(), true), UNMAP_CACHE_SIZE,
                LifecycleListener.NO_OP);
        mapping = new DynamicMappingImpl(regionMapper, true);
        move(0);
    }

    private void move(final long position) {
        if (!mapping.moveTo(position, DynamicMapping.STRETCH_LENGTH)) {
            throw new IllegalStateException("Mapping " + mapping + " not moved to position " + position);
        }
    }

    @TearDown(Level.Trial)
    public void tearDown() throws IOException {
        System.out.println();
        System.out.println(regionMapper);
        mapping.close();
        try (final Stream<Path> paths = Files.walk(directory)) {
            for (final Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }

    @Benchmark
    public void crossRegion() {
        region = (region + 1) & (REGIONS - 1);
        move((long) region * REGION_SIZE);
        Blackhole.consumeCPU(work);
    }

    @Benchmark
    public void workOnly() {
        Blackhole.consumeCPU(work);
    }
}
