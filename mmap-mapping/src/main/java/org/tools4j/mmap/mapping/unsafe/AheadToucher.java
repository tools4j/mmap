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
import org.tools4j.mmap.core.base.NanoClock;
import org.tools4j.mmap.core.internal.FileStores;
import org.tools4j.mmap.mapping.api.RegionMetrics;
import org.tools4j.mmap.mapping.config.MappingConfigurations;
import org.tools4j.mmap.mapping.config.PreTouchMethod;
import org.tools4j.mmap.mapping.config.TouchAheadMode;
import org.tools4j.mmap.mapping.unsafe.AdaptiveAheadToucher.DistanceSettings;

import java.io.File;

/**
 * Touches the pages of a requester's mapping ahead of its use on the runtime thread of an async region mapper: the
 * regions {@linkplain #mappedCallback() mapped ahead}, and ahead of the requester's position in the direction it moves.
 * Plain state, runtime thread only, read for describing after the runner stopped.
 */
interface AheadToucher extends Describable {
    /**
     * Returns a toucher for the resolved touch-ahead mode with the other settings of the system properties, retouching
     * whole regions after a sync for a writable mapping on disk, or null if touching ahead is off.
     *
     * @param touchAheadMode the resolved touch-ahead mode
     * @param preTouchMethod how pages are touched
     * @param regionMetrics  the region metrics of the mapping
     * @param writable       whether the mapping is writable
     * @param file           the mapped file
     * @param source         the source of warnings
     * @param errorListener  the listener warned when pages are touched instead of populated
     * @return the toucher, null for {@link TouchAheadMode#OFF}
     */
    static AheadToucher create(final TouchAheadMode touchAheadMode, final PreTouchMethod preTouchMethod,
                               final RegionMetrics regionMetrics, final boolean writable, final File file,
                               final Describable source, final ErrorListener errorListener) {
        if (touchAheadMode == TouchAheadMode.OFF) {
            return null;
        }
        final PageToucher pageToucher = new PageToucher(preTouchMethod, writable, source, file, errorListener);
        final int chunk = MappingConfigurations.defaultTouchAheadChunk();
        final int overlap = MappingConfigurations.defaultTouchAheadOverlap();
        if (touchAheadMode == TouchAheadMode.ADAPTIVE) {
            return new AdaptiveAheadToucher(new DistanceSettings(), chunk, overlap, NanoClock.SYSTEM, regionMetrics,
                    pageToucher);
        }
        final boolean retouchesAfterSync = writable && !FileStores.isInMemory(FileStores.type(file));
        return new RegionAheadToucher(retouchesAfterSync, chunk, overlap, regionMetrics, pageToucher);
    }

    /** The requester's region and position, published by its mapping, null if the toucher doesn't follow them */
    TouchAheadState state();

    /** Touches each region mapped ahead, before the requester uses it */
    AheadMapper.MappedCallback mappedCallback();

    /**
     * Touches ahead of the requester's position, at most a chunk.
     *
     * @param fileMapper the file mapper of the runtime thread, counting the syncs of the file
     * @return 1 if pages were touched, else 0
     */
    int touch(FileMapper fileMapper);
}
