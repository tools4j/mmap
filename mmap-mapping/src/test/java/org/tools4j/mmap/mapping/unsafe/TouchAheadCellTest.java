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

import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_ADDRESS;
import static org.tools4j.mmap.mapping.api.NullValues.NULL_POSITION;
import static org.tools4j.mmap.mapping.unsafe.RecordingRegionMapper.position;

/**
 * Unit test for {@link TouchAheadCell}, both sides on the test thread unless waiting for a release.
 */
class TouchAheadCellTest {

    private final RecordingRegionMapper regionMapper = new RecordingRegionMapper(8);
    private final TouchAheadCell cell = new TouchAheadCell();
    private long regionPosition = NULL_POSITION;
    private long regionAddress = NULL_ADDRESS;

    /** Moves to the region like a mapping, reusing it if left and still mapped */
    private List<String> move(final int region) {
        final long position = position(region);
        final long reused = cell.reuse(position);
        final long address = reused != NULL_ADDRESS ? reused : regionMapper.map(position, MappingMode.MAP_OR_CREATE);
        cell.regionChanged(position + 8, position, address, regionPosition, regionAddress, regionMapper);
        regionPosition = position;
        regionAddress = address;
        return regionMapper.takeCalls();
    }

    private List<String> close() {
        cell.close(regionPosition, regionAddress, regionMapper);
        return regionMapper.takeCalls();
    }

    @Test
    void publishesRegionAndPosition() {
        assertEquals(NULL_ADDRESS, cell.regionAddress());
        move(2);
        assertEquals(regionAddress, cell.regionAddress());
        assertEquals(position(2) + 8, cell.position());
        cell.moved(position(2) + 16);
        assertEquals(position(2) + 8, cell.position(), "same page");
        cell.moved(position(3) + 8);
        assertEquals(position(3) + 8, cell.position(), "next page");
        close();
        assertEquals(NULL_ADDRESS, cell.regionAddress());
        assertEquals(NULL_POSITION, cell.position());
    }

    @Test
    void unmapsRegionLeftWhileNotHeld() {
        assertEquals(List.of("map:0"), move(0));
        assertEquals(List.of("map:1", "unmap:0"), move(1));
        assertEquals(List.of("unmap:1"), close());
        assertEquals(0, regionMapper.mapped());
    }

    @Test
    void defersRegionLeftWhileHeldUntilReleased() {
        move(0);
        final long held = cell.regionAddress();
        assertTrue(cell.hold(held));
        assertEquals(List.of("map:1"), move(1));
        assertEquals(List.of("map:2", "unmap:1"), move(2));
        cell.release();
        assertEquals(List.of("map:3", "unmap:2", "unmap:0"), move(3));
        assertEquals(List.of("unmap:3"), close());
        assertEquals(0, regionMapper.mapped());
    }

    @Test
    void holdFailsAfterRegionChanged() {
        move(0);
        final long read = cell.regionAddress();
        move(1);
        assertFalse(cell.hold(read));
        assertEquals(List.of("map:2", "unmap:1"), move(2), "released, not deferred");
        close();
        assertEquals(0, regionMapper.mapped());
    }

    @Test
    void reusesDeferredRegionWhenMovingBack() {
        move(0);
        final long held = cell.regionAddress();
        assertTrue(cell.hold(held));
        move(1);
        assertEquals(List.of("unmap:1"), move(0), "not mapped again");
        assertEquals(held, regionAddress);
        cell.release();
        assertEquals(List.of("map:1", "unmap:0"), move(1), "released and left");
        close();
        assertEquals(0, regionMapper.mapped());
    }

    @Test
    void reusesDeferredRegionReleasedJustBeforeMovingBack() {
        move(0);
        final long held = cell.regionAddress();
        assertTrue(cell.hold(held));
        move(1);
        cell.release();
        assertEquals(List.of("unmap:1"), move(0), "reused, not unmapped");
        assertEquals(held, regionAddress);
        assertEquals(List.of("map:1", "unmap:0"), move(1));
        close();
        assertEquals(0, regionMapper.mapped());
    }

    @Test
    void unmapsReusedRegionLeftAgainOnceReleased() {
        move(0);
        final long held = cell.regionAddress();
        assertTrue(cell.hold(held));
        move(1);
        move(0);
        assertEquals(List.of("map:2"), move(2), "still held");
        cell.release();
        assertEquals(List.of("map:3", "unmap:2", "unmap:0"), move(3));
        close();
        assertEquals(0, regionMapper.mapped());
    }

    @Test
    void defersNextHeldRegionAfterRelease() {
        move(0);
        final long first = cell.regionAddress();
        assertTrue(cell.hold(first));
        move(1);
        cell.release();
        final long second = cell.regionAddress();
        assertTrue(cell.hold(second));
        assertEquals(List.of("map:2", "unmap:0"), move(2));
        cell.release();
        assertEquals(List.of("map:3", "unmap:2", "unmap:1"), move(3));
        close();
        assertEquals(0, regionMapper.mapped());
    }

    @Test
    void closeWaitsUntilReleased() throws InterruptedException {
        move(0);
        final long held = cell.regionAddress();
        assertTrue(cell.hold(held));
        final Thread closer = new Thread(this::close);
        closer.start();
        closer.join(100);
        assertTrue(closer.isAlive(), "waits for the release");
        cell.release();
        closer.join(TimeUnit.SECONDS.toMillis(10));
        assertFalse(closer.isAlive());
        assertEquals(0, regionMapper.mapped());
    }

    /**
     * The toucher holds and releases on its own thread while the mapping moves, mostly back to the region it left:
     * a held region stays mapped until released, and every region is unmapped once
     */
    @Test
    void heldRegionStaysMappedWhileMappingMovesConcurrently() throws InterruptedException {
        final int regions = 4;
        final int minCount = 1000;
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        final AtomicLong holds = new AtomicLong();
        final AtomicReference<String> failure = new AtomicReference<>();
        final Thread toucher = toucher(holds, failure);
        toucher.start();
        long reuses = 0;
        try {
            final Random random = new Random(1);
            int region = 0;
            int left = 1;
            move(region);
            while ((holds.get() < minCount || reuses < minCount) && failure.get() == null &&
                    System.nanoTime() < deadline) {
                final int next = random.nextInt(4) == 0 ? random.nextInt(regions) : left;
                if (next == region) {
                    continue;
                }
                if (!move(next).contains("map:" + next)) {
                    reuses++;
                }
                left = region;
                region = next;
            }
            close();
        } finally {
            toucher.interrupt();
            toucher.join(TimeUnit.SECONDS.toMillis(10));
        }
        assertNull(failure.get());
        assertEquals(0, regionMapper.mapped(), "every region unmapped");
        assertTrue(holds.get() >= minCount && reuses >= minCount, "holds=" + holds + ", reuses=" + reuses);
    }

    /** A toucher holding the live region until interrupted, counting holds, failing if a held region is unmapped */
    private Thread toucher(final AtomicLong holds, final AtomicReference<String> failure) {
        return new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                final long address = cell.regionAddress();
                if (address == NULL_ADDRESS || !cell.hold(address)) {
                    continue;
                }
                for (int i = 0; i < 16; i++) {
                    if (!regionMapper.isMapped(address)) {
                        failure.compareAndSet(null, "held address unmapped: " + address);
                    }
                }
                cell.release();
                holds.incrementAndGet();
            }
        }, "toucher");
    }
}
