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
import org.tools4j.mmap.core.base.Describable;
import org.tools4j.mmap.core.config.CoreConfigurations;
import org.tools4j.mmap.mapping.config.PreTouchMethod;
import org.tools4j.mmap.mapping.config.TouchAheadMode;
import org.tools4j.mmap.mapping.impl.RegionMetricsImpl;

import java.io.File;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.tools4j.mmap.core.internal.Pages.PAGE_SIZE;

/**
 * Unit test for {@link AheadToucher#create(TouchAheadMode, PreTouchMethod, org.tools4j.mmap.mapping.api.RegionMetrics,
 * boolean, File, Describable, org.tools4j.mmap.core.base.ErrorListener)}.
 */
class AheadToucherTest {

    private static final int REGION_SIZE = 64 * PAGE_SIZE;

    private static AheadToucher create(final TouchAheadMode mode, final boolean writable, final File file) {
        return AheadToucher.create(mode, PreTouchMethod.AUTO,
                new RegionMetricsImpl(REGION_SIZE, false, REGION_SIZE, false), writable, file,
                mock(Describable.class), CoreConfigurations.defaultErrorListener());
    }

    @Test
    void createsNoToucherIfOff() {
        assertNull(create(TouchAheadMode.OFF, true, new File(System.getProperty("user.dir"), "build")));
    }

    @Test
    void createsAnAdaptiveToucherFollowingThePosition() {
        final File disk = new File(System.getProperty("user.dir"), "build");
        assertInstanceOf(AdaptiveAheadToucher.class, create(TouchAheadMode.ADAPTIVE, true, disk));
        assertNotNull(create(TouchAheadMode.ADAPTIVE, false, disk).state());
    }

    @Test
    void createsARegionToucherFollowingThePositionForWritableFilesOnDiskOnly() {
        final File disk = new File(System.getProperty("user.dir"), "build");
        assertInstanceOf(RegionAheadToucher.class, create(TouchAheadMode.REGION, true, disk));
        assertNotNull(create(TouchAheadMode.REGION, true, disk).state());
        assertNull(create(TouchAheadMode.REGION, false, disk).state());
        final File shm = new File("/dev/shm");
        if (shm.isDirectory()) {
            assertNull(create(TouchAheadMode.REGION, true, shm).state());
        }
    }
}
