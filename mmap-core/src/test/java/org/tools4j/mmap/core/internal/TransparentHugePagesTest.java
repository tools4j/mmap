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

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Unit test for {@link TransparentHugePages}.
 */
class TransparentHugePagesTest {

    private static final List<String> MOUNT_INFO = List.of(
            "22 1 259:1 / / rw,relatime shared:1 - ext4 /dev/nvme0n1p1 rw",
            "25 22 0:23 / /dev/shm rw,nosuid,nodev shared:4 - tmpfs tmpfs rw,inode64",
            "40 22 0:35 / /mnt/thp rw,relatime shared:20 - tmpfs tmpfs rw,size=1048576k,huge=advise,inode64",
            "41 40 0:36 / /mnt/thp/always rw,relatime - tmpfs tmpfs rw,huge=always",
            "42 22 0:37 / /mnt/with\\040space rw,relatime - tmpfs tmpfs rw,huge=within_size",
            "43 22 0:38 / /mnt/thp-disk rw,relatime - xfs /dev/loop0 rw",
            "44 22 0:39 / /mnt/over rw - tmpfs tmpfs rw,huge=advise",
            "45 22 0:40 / /mnt/over rw - ext4 /dev/loop1 rw",
            "incomplete line");

    @Test
    void hugeOptionIsTheOneOfTheLongestMountPointContainingThePath() {
        assertEquals(TransparentHugePages.ADVISE, TransparentHugePages.hugeOption("/mnt/thp", MOUNT_INFO));
        assertEquals(TransparentHugePages.ADVISE, TransparentHugePages.hugeOption("/mnt/thp/q/f.mmq", MOUNT_INFO));
        assertEquals("always", TransparentHugePages.hugeOption("/mnt/thp/always/f.mmq", MOUNT_INFO));
        assertEquals("within_size", TransparentHugePages.hugeOption("/mnt/with space/f.mmq", MOUNT_INFO));
        assertEquals(TransparentHugePages.NEVER, TransparentHugePages.hugeOption("/dev/shm/f.mmq", MOUNT_INFO));
    }

    @Test
    void hugeOptionIsNullOutsideTmpfs() {
        assertNull(TransparentHugePages.hugeOption("/home/user/f.mmq", MOUNT_INFO));
        assertNull(TransparentHugePages.hugeOption("/mnt/thp-disk/f.mmq", MOUNT_INFO), "not /mnt/thp");
        assertNull(TransparentHugePages.hugeOption("/mnt/over/f.mmq", MOUNT_INFO), "mounted over");
        assertNull(TransparentHugePages.hugeOption("/f.mmq", List.of()));
    }

    @Test
    void unescapesOctalEscapes() {
        assertEquals("/a b\tc\\d", TransparentHugePages.unescape("/a\\040b\\011c\\134d"));
        assertEquals("/a\\09", TransparentHugePages.unescape("/a\\09"));
        assertEquals("/plain", TransparentHugePages.unescape("/plain"));
    }

    @Test
    void selectedIsTheSettingInBrackets() {
        assertEquals("never", TransparentHugePages.selected("always within_size advise [never] deny force\n"));
        assertEquals("force", TransparentHugePages.selected("always within_size advise never deny [force]"));
        assertEquals("2097152", TransparentHugePages.selected("2097152\n"));
    }

    @Test
    void sizeIsAPowerOfTwoOnLinuxOnly() {
        final long size = TransparentHugePages.size();
        assertEquals(0, size & (size - 1), "size=" + size);
        if (!OS.LINUX) {
            assertEquals(0, size);
        }
    }
}
