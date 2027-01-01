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

import org.tools4j.mmap.core.base.Describable;
import org.tools4j.mmap.core.base.ErrorListener;
import org.tools4j.mmap.core.internal.FileStores;
import org.tools4j.mmap.core.unsafe.ContiguousMappingSupport;
import org.tools4j.mmap.core.unsafe.ContiguousMappings;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.config.MappingConfigurations;
import org.tools4j.mmap.mapping.config.MirrorMappingMode;

import java.io.File;
import java.nio.channels.FileChannel;
import java.util.concurrent.atomic.AtomicInteger;

import static org.tools4j.mmap.mapping.config.MappingConfigurations.MIRROR_MAPPING_PROPERTY;

/**
 * Mirror maps the window of the last region of a rolling file: the region together with the first region of the next
 * file, contiguously through {@link ContiguousMappings}, allocating nothing if successful. Mapping is confined to one
 * thread, as it passes the channels in arrays of its own: each further thread uses a {@link #copy()}; unmapping is
 * thread-safe.
 */
final class MirrorWindowMapper {
    private static final AtomicInteger REPORTED_SUPPORT = new AtomicInteger();

    private final int regionSize;
    private final long lastRegionPosition;
    private final FileChannel.MapMode mapMode;
    private final long alignment;
    private final FileChannel[] channels = new FileChannel[2];
    private final long[] positions;

    private MirrorWindowMapper(final int regionSize,
                               final long lastRegionPosition,
                               final FileChannel.MapMode mapMode,
                               final long alignment) {
        this.regionSize = regionSize;
        this.lastRegionPosition = lastRegionPosition;
        this.mapMode = mapMode;
        this.alignment = alignment;
        this.positions = new long[]{lastRegionPosition, 0};
    }

    /**
     * Returns a new mirror window mapper of the same windows, for use by another thread.
     *
     * @return a copy with its own arrays
     */
    MirrorWindowMapper copy() {
        return new MirrorWindowMapper(regionSize, lastRegionPosition, mapMode, alignment);
    }

    /**
     * Returns a mirror window mapper if mirror mapping is wanted, allowed by the mirror mapping mode and supported,
     * and null otherwise, warning once per JVM and cause if mode {@link MirrorMappingMode#AUTO} finds no support.
     *
     * @param mirror        whether mirror mapping is wanted, with overlap
     * @param baseFile      the base file of the rolling files
     * @param maxFileSize   the size of each file
     * @param regionSize    the region size
     * @param accessMode    the access mode of the mappings
     * @param source        the source of the warning
     * @param errorListener the listener warned
     * @return the mirror window mapper, or null to map the last region of a file alone
     */
    static MirrorWindowMapper createIfEnabled(final boolean mirror,
                                              final File baseFile,
                                              final long maxFileSize,
                                              final int regionSize,
                                              final AccessMode accessMode,
                                              final Describable source,
                                              final ErrorListener errorListener) {
        if (!mirror || MappingConfigurations.defaultMirrorMappingMode() == MirrorMappingMode.OFF) {
            return null;
        }
        final ContiguousMappingSupport support = ContiguousMappings.support(false);
        if (support != ContiguousMappingSupport.SUPPORTED) {
            if (firstReport(support)) {
                errorListener.onWarning(source, "Mirror mapping is off, as " + support.description() +
                        ", for file " + baseFile + " and others: the last region of a rolling file is mapped alone, " +
                        "so a slice cannot extend into the next file; set " + MIRROR_MAPPING_PROPERTY +
                        "=OFF to map so without warning");
            }
            return null;
        }
        final long alignment = Math.max(ContiguousMappings.granularity(), FileStores.hugePageSize(baseFile));
        return new MirrorWindowMapper(regionSize, maxFileSize - regionSize, accessMode.mapMode(), alignment);
    }

    /** Returns true if the given mapping of a file is its mirror window, the last region mapped with the next one */
    boolean isWindow(final long positionInFile, final long length) {
        return positionInFile == lastRegionPosition && length == 2L * regionSize;
    }

    /** Returns the position of the last region in its file */
    long lastRegionPosition() {
        return lastRegionPosition;
    }

    int regionSize() {
        return regionSize;
    }

    /**
     * Maps the window of the last region of a file and the first region of the next one, both existing; allocates
     * nothing if successful. Called by the thread of this mapper only.
     *
     * @param lastChannel the channel of the file whose last region is mapped
     * @param nextChannel the channel of the next file
     * @return the address of the window
     */
    long map(final FileChannel lastChannel, final FileChannel nextChannel) {
        channels[0] = lastChannel;
        channels[1] = nextChannel;
        try {
            return ContiguousMappings.map(channels, positions, 2, regionSize, mapMode, alignment);
        } finally {
            channels[0] = null;
            channels[1] = null;
        }
    }

    void unmap(final long address) {
        ContiguousMappings.unmap(address, regionSize, 2);
    }

    /** Returns true the first time per JVM for the given support */
    private static boolean firstReport(final ContiguousMappingSupport support) {
        final int bit = 1 << support.ordinal();
        int reported;
        do {
            reported = REPORTED_SUPPORT.get();
            if ((reported & bit) != 0) {
                return false;
            }
        } while (!REPORTED_SUPPORT.compareAndSet(reported, reported | bit));
        return true;
    }
}
