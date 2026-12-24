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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.tools4j.mmap.core.base.Describable;
import org.tools4j.mmap.core.base.ErrorListener;
import org.tools4j.mmap.core.buffer.MemoryBufferFlyweight;
import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.core.buffer.MutableMemoryBuffer;
import org.tools4j.mmap.core.internal.FileChannels;
import org.tools4j.mmap.core.internal.PageAdviceResult;
import org.tools4j.mmap.core.unsafe.UnsafeAccess;
import org.tools4j.mmap.mapping.config.PreTouchMode;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel.MapMode;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Unit test for {@link PreToucher}.
 */
class PreToucherTest {

    private static final int PAGE_SIZE = UnsafeAccess.pageSize();
    private static final int PAGES = 4;
    private static final int LENGTH = PAGES * PAGE_SIZE;
    private static final long MAX_WAIT_MILLIS = 10_000;
    private static final Describable OWNER = sb -> sb.append("PreToucherTest");
    private static final File FILE = new File("pre-touched.map");

    @TempDir
    Path tempDir;

    private final MutableMemoryBuffer buffer = MemoryBuffers.allocateDirect(LENGTH, PAGE_SIZE);
    private final long address = buffer.address();

    @Test
    void preTouchLeavesDataUnchanged() {
        for (int offset = 0; offset < LENGTH; offset += Long.BYTES) {
            //every other page has data, including the first word that is touched
            buffer.putLong(offset, (offset / PAGE_SIZE) % 2 == 0 ? offset + 1 : 0);
        }
        touchingPreToucher().preTouch(0, LENGTH, address);
        for (int offset = 0; offset < LENGTH; offset += Long.BYTES) {
            assertEquals((offset / PAGE_SIZE) % 2 == 0 ? offset + 1 : 0, buffer.getLong(offset), "offset=" + offset);
        }
    }

    @Test
    void preTouchLosesNoValueWrittenConcurrently() throws InterruptedException {
        final int writes = 100_000;
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final Thread writer = new Thread(() -> {
            try {
                for (int value = 1; value <= writes; value++) {
                    for (int page = 0; page < PAGES; page++) {
                        buffer.putLongVolatile(page * PAGE_SIZE, value);
                    }
                }
            } catch (final Throwable t) {
                error.set(t);
            }
        }, "writer");
        final PreToucher preToucher = touchingPreToucher();
        writer.start();
        while (writer.isAlive()) {
            preToucher.reset();
            preToucher.preTouch(0, LENGTH, address);
        }
        writer.join(MAX_WAIT_MILLIS);
        assertFalse(writer.isAlive(), "writer still running");
        assertNull(error.get());
        for (int page = 0; page < PAGES; page++) {
            assertEquals(writes, buffer.getLongVolatile(page * PAGE_SIZE), "page=" + page);
        }
    }

    @ParameterizedTest(name = "preTouch={0}")
    @EnumSource(PreTouchMode.class)
    void preTouchOfFileMappingsLeavesDataUnchanged(final PreTouchMode preTouchMode) throws IOException {
        final File fileName = tempDir.resolve(preTouchMode + ".map").toFile();
        try (final RandomAccessFile file = new RandomAccessFile(fileName, "rw")) {
            file.setLength(LENGTH);
            final long writable = FileChannels.map(file.getChannel(), MapMode.READ_WRITE, 0, LENGTH);
            final long readOnly = FileChannels.map(file.getChannel(), MapMode.READ_ONLY, 0, LENGTH);
            try {
                final MemoryBufferFlyweight mapping = MemoryBuffers.flyweight();
                mapping.wrap(writable, LENGTH);
                for (int offset = 0; offset < LENGTH; offset += PAGE_SIZE) {
                    mapping.putLong(offset, offset + 1);
                }
                new PreToucher(OWNER, FILE, true, preTouchMode, ErrorListener.NO_OP).preTouch(0, LENGTH, writable);
                //touching a read-only mapping would crash the JVM
                new PreToucher(OWNER, FILE, false, preTouchMode, ErrorListener.NO_OP).preTouch(0, LENGTH, readOnly);
                mapping.wrap(readOnly, LENGTH);
                for (int offset = 0; offset < LENGTH; offset += PAGE_SIZE) {
                    assertEquals(offset + 1, mapping.getLong(offset), "offset=" + offset);
                }
            } finally {
                FileChannels.unmap(readOnly, LENGTH);
                FileChannels.unmap(writable, LENGTH);
            }
        }
    }

    @Test
    void preTouchModesWarnAboutNotUsingMadviseAsDocumented() {
        for (final PageAdviceResult population : PageAdviceResult.values()) {
            assertFalse(PreToucher.warns(PreTouchMode.TOUCH, population), "TOUCH, " + population);
            assertEquals(population == PageAdviceResult.NATIVE_ACCESS_DISABLED,
                    PreToucher.warns(PreTouchMode.AUTO, population), "AUTO, " + population);
            assertEquals(population.unsupported(), PreToucher.warns(PreTouchMode.MADVISE, population),
                    "MADVISE, " + population);
        }
    }

    private static PreToucher touchingPreToucher() {
        return new PreToucher(OWNER, FILE, true, PreTouchMode.TOUCH, ErrorListener.NO_OP);
    }
}
