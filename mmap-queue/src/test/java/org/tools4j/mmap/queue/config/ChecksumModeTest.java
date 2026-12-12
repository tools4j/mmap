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
package org.tools4j.mmap.queue.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Unit test for {@link ChecksumMode}.
 */
class ChecksumModeTest {
    @Test
    void autoFollowsTheResolvedSyncMode() {
        assertEquals(ChecksumMode.ON, ChecksumMode.AUTO.resolve(SyncMode.ON));
        assertEquals(ChecksumMode.OFF, ChecksumMode.AUTO.resolve(SyncMode.OFF));
        assertThrows(IllegalArgumentException.class, () -> ChecksumMode.AUTO.resolve(SyncMode.AUTO));
    }

    @Test
    void onAndOffAreResolvedAsTheyAre() {
        for (final SyncMode syncMode : SyncMode.values()) {
            assertEquals(ChecksumMode.ON, ChecksumMode.ON.resolve(syncMode));
            assertEquals(ChecksumMode.OFF, ChecksumMode.OFF.resolve(syncMode));
        }
    }
}
