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
 * Unit test for {@link TouchAheadState}, both sides on the test thread unless waiting for a release.
 */
class TouchAheadStateTest {

    private final RecordingRegionMapper regionMapper = new RecordingRegionMapper(8);
    private final TouchAheadState state = new TouchAheadState();
    private long regionPosition = NULL_POSITION;
    private long regionAddress = NULL_ADDRESS;

    /** Moves to the region like a mapping, reusing it if left and still mapped, odd regions mapped with the next */
    private List<String> move(final int region) {
        final long position = position(region);
        final long reused = state.reuse(position);
        final long address = reused != NULL_ADDRESS ? reused : regionMapper.map(position, MappingMode.MAP_OR_CREATE);
        state.regionChanged(position + 8, position, address, region % 2 == 1, regionPosition, regionAddress,
                regionMapper);
        regionPosition = position;
        regionAddress = address;
        return regionMapper.takeCalls();
    }

    private List<String> close() {
        state.close(regionPosition, regionAddress, regionMapper);
        return regionMapper.takeCalls();
    }

    @Test
    void publishesRegionAndPosition() {
        assertEquals(NULL_ADDRESS, state.regionAddress());
        move(2);
        assertEquals(regionAddress, state.regionAddress());
        assertEquals(position(2) + 8, state.position());
        state.moved(position(2) + 16);
        assertEquals(position(2) + 8, state.position(), "same page");
        state.moved(position(3) + 8);
        assertEquals(position(3) + 8, state.position(), "next page");
        close();
        assertEquals(NULL_ADDRESS, state.regionAddress());
        assertEquals(NULL_POSITION, state.position());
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
        final long held = state.regionAddress();
        assertTrue(state.hold(held));
        assertEquals(List.of("map:1"), move(1));
        assertEquals(List.of("map:2", "unmap:1"), move(2));
        state.release();
        assertEquals(List.of("map:3", "unmap:2", "unmap:0"), move(3));
        assertEquals(List.of("unmap:3"), close());
        assertEquals(0, regionMapper.mapped());
    }

    @Test
    void holdFailsAfterRegionChanged() {
        move(0);
        final long read = state.regionAddress();
        move(1);
        assertFalse(state.hold(read));
        assertEquals(List.of("map:2", "unmap:1"), move(2), "released, not deferred");
        close();
        assertEquals(0, regionMapper.mapped());
    }

    @Test
    void reusesDeferredRegionWhenMovingBack() {
        move(0);
        final long held = state.regionAddress();
        assertTrue(state.hold(held));
        move(1);
        assertEquals(List.of("unmap:1"), move(0), "not mapped again");
        assertEquals(held, regionAddress);
        state.release();
        assertEquals(List.of("map:1", "unmap:0"), move(1), "released and left");
        close();
        assertEquals(0, regionMapper.mapped());
    }

    @Test
    void reusesDeferredRegionReleasedJustBeforeMovingBack() {
        move(0);
        final long held = state.regionAddress();
        assertTrue(state.hold(held));
        move(1);
        state.release();
        assertEquals(List.of("unmap:1"), move(0), "reused, not unmapped");
        assertEquals(held, regionAddress);
        assertEquals(List.of("map:1", "unmap:0"), move(1));
        close();
        assertEquals(0, regionMapper.mapped());
    }

    @Test
    void unmapsReusedRegionLeftAgainOnceReleased() {
        move(0);
        final long held = state.regionAddress();
        assertTrue(state.hold(held));
        move(1);
        move(0);
        assertEquals(List.of("map:2"), move(2), "still held");
        state.release();
        assertEquals(List.of("map:3", "unmap:2", "unmap:0"), move(3));
        close();
        assertEquals(0, regionMapper.mapped());
    }

    @Test
    void defersNextHeldRegionAfterRelease() {
        move(0);
        final long first = state.regionAddress();
        assertTrue(state.hold(first));
        move(1);
        state.release();
        final long second = state.regionAddress();
        assertTrue(state.hold(second));
        assertEquals(List.of("map:2", "unmap:0"), move(2));
        state.release();
        assertEquals(List.of("map:3", "unmap:2", "unmap:1"), move(3));
        close();
        assertEquals(0, regionMapper.mapped());
    }

    @Test
    void holdsWithOverlapOnlyARegionMappedWithTheNext() {
        move(1);
        final long held = state.regionAddress();
        assertEquals(regionAddress, held, "address without flags");
        assertTrue(state.hold(held));
        assertTrue(state.heldOverlap());
        assertEquals(List.of("map:2"), move(2));
        assertEquals(List.of("unmap:2"), move(1), "reused");
        state.release();
        assertTrue(state.hold(state.regionAddress()));
        assertTrue(state.heldOverlap(), "reused with its overlap");
        state.release();
        assertEquals(List.of("map:2", "unmap:1"), move(2));
        assertTrue(state.hold(state.regionAddress()));
        assertFalse(state.heldOverlap());
        state.release();
        close();
        assertEquals(0, regionMapper.mapped());
    }

    @Test
    void closeWaitsUntilReleased() throws InterruptedException {
        move(0);
        final long held = state.regionAddress();
        assertTrue(state.hold(held));
        final Thread closer = new Thread(this::close);
        closer.start();
        closer.join(100);
        assertTrue(closer.isAlive(), "waits for the release");
        state.release();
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
                final long address = state.regionAddress();
                if (address == NULL_ADDRESS || !state.hold(address)) {
                    continue;
                }
                for (int i = 0; i < 16; i++) {
                    if (!regionMapper.isMapped(address)) {
                        failure.compareAndSet(null, "held address unmapped: " + address);
                    }
                }
                state.release();
                holds.incrementAndGet();
            }
        }, "toucher");
    }
}
