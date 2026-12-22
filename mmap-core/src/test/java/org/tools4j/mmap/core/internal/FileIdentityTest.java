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
package org.tools4j.mmap.core.internal;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.tools4j.mmap.core.internal.FileIdentity.UNKNOWN_BIRTH_TIME;

/**
 * Unit test for {@link FileIdentity}.
 */
class FileIdentityTest {
    @Test
    void matchesSameIdAndBirthTimeUnlessUnknown() {
        final FileIdentity identity = new FileIdentity(7, 1000);
        assertTrue(identity.matches(new FileIdentity(7, 1000)), "same file");
        assertFalse(identity.matches(new FileIdentity(8, 1000)), "other ID");
        assertFalse(identity.matches(new FileIdentity(7, 2000)), "reused ID, other birth time");
        assertTrue(identity.matches(new FileIdentity(7, UNKNOWN_BIRTH_TIME)), "birth time unknown to the other");
        assertTrue(new FileIdentity(7, UNKNOWN_BIRTH_TIME).matches(identity), "birth time unknown to this");
        assertFalse(new FileIdentity(7, UNKNOWN_BIRTH_TIME).matches(new FileIdentity(8, UNKNOWN_BIRTH_TIME)),
                "other ID, birth times unknown");
    }
}
