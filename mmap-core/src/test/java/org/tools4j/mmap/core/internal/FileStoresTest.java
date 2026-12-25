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
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.UncheckedIOException;
import java.nio.file.NoSuchFileException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit test for {@link FileStores}.
 */
class FileStoresTest {
    @Test
    void tellsFileSystemsInMemoryAndNetworkFileSystemsApart(@TempDir final File dir) {
        assertFalse(FileStores.type(dir).isEmpty());
        assertEquals(FileStores.type(dir), FileStores.type(new File(dir, "not-created-yet")), "through the directory");
        assertTrue(FileStores.isInMemory("tmpfs"));
        assertFalse(FileStores.isInMemory("ext4"));
        assertTrue(FileStores.isNetwork("nfs4"));
        assertTrue(FileStores.isNetwork("smbfs"));
        assertTrue(FileStores.isNetwork("fuse.sshfs"));
        assertFalse(FileStores.isNetwork("fuse.encfs"));
        assertFalse(FileStores.isNetwork("apfs"));
    }

    @Test
    void hugePageSizeIsZeroUnlessOnHugetlbfs(@TempDir final File dir) {
        final long expected = FileStores.HUGETLBFS.equals(FileStores.type(dir)) ? FileStores.hugePageSize(dir) : 0;
        assertEquals(expected, FileStores.hugePageSize(dir));
        assertEquals(expected, FileStores.hugePageSize(new File(dir, "not-created-yet")), "through the directory");
        assertTrue(FileStores.isInMemory(FileStores.HUGETLBFS));
    }

    @Test
    void fileInAMissingDirectoryIsRejected(@TempDir final File dir) {
        final File file = new File(dir, "missing/file");
        for (final Executable lookup : new Executable[] {() -> FileStores.type(file),
                () -> FileStores.hugePageSize(file)}) {
            final UncheckedIOException e = assertThrows(UncheckedIOException.class, lookup);
            assertInstanceOf(NoSuchFileException.class, e.getCause());
            assertTrue(e.getMessage().contains("neither the file nor its directory exists"), e.getMessage());
        }
    }
}
