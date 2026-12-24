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
import org.tools4j.mmap.core.base.Describable;
import org.tools4j.mmap.core.base.ErrorListener;
import org.tools4j.mmap.core.internal.LockFile;
import org.tools4j.mmap.mapping.api.FileInitialiser;
import org.tools4j.mmap.mapping.api.PreAccessHook;
import org.tools4j.mmap.mapping.config.ZeroFillMode;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.tools4j.mmap.mapping.api.AccessMode.READ_ONLY;
import static org.tools4j.mmap.mapping.api.AccessMode.READ_WRITE;

/**
 * Unit test for {@link FileProvisioning} and the {@link FileProvisioner}s it chooses.
 */
class FileProvisioningTest {
    private static final Describable OWNER = sb -> sb.append("FileProvisioningTest");
    private static final long HUGE_PAGE_SIZE = 64 * 1024;

    @TempDir
    Path tempDir;

    private static FileProvisioning provisioning(final FileInitialiser initialiser,
                                                 final long minFileSize,
                                                 final ZeroFillMode zeroFillMode) {
        return new FileProvisioning(OWNER, initialiser, minFileSize, zeroFillMode, ErrorListener.NO_OP);
    }

    @Test
    void initialisersWritingToTheFileAreRejectedOnHugetlbfs() {
        final File file = tempDir.resolve("huge.map").toFile();
        assertThrows(IllegalArgumentException.class, () -> provisioning(FileInitialiser.MINUS_ONE, HUGE_PAGE_SIZE,
                ZeroFillMode.AUTO).forFile(file, READ_WRITE, HUGE_PAGE_SIZE, HugePageAdvisor.NONE));
        assertThrows(IllegalArgumentException.class, () -> provisioning(FileInitialiser.ZERO, HUGE_PAGE_SIZE,
                ZeroFillMode.WRITE).forFile(file, READ_WRITE, HUGE_PAGE_SIZE, HugePageAdvisor.NONE));
        assertThrows(IllegalArgumentException.class, () -> provisioning(FileInitialiser.ZERO, HUGE_PAGE_SIZE / 2,
                ZeroFillMode.AUTO).forFile(file, READ_WRITE, HUGE_PAGE_SIZE, HugePageAdvisor.NONE), "min file size");
        provisioning(FileInitialiser.MINUS_ONE, HUGE_PAGE_SIZE / 2, ZeroFillMode.WRITE)
                .forFile(file, READ_ONLY, HUGE_PAGE_SIZE, HugePageAdvisor.NONE);//only checked, never written
    }

    @Test
    void hugePageFilesAreExtendedInHugePageMultiplesOnly() throws IOException {
        for (final FileInitialiser initialiser : new FileInitialiser[] {FileInitialiser.LAZY, FileInitialiser.ZERO}) {
            final File file = tempDir.resolve("huge_" + initialiser + ".map").toFile();
            final FileProvisioner provisioner = provisioning(initialiser, HUGE_PAGE_SIZE, ZeroFillMode.AUTO)
                    .forFile(file, READ_WRITE, HUGE_PAGE_SIZE, HugePageAdvisor.NONE);
            try (final RandomAccessFile raf = new RandomAccessFile(file, "rw");
                 final LockFile lock = LockFile.openReadWrite(LockFile.fileFor(file))) {
                lock.lock();
                try {
                    provisioner.open(lock, raf);
                    assertEquals(HUGE_PAGE_SIZE, raf.length(), initialiser.toString());
                    provisioner.extend(lock, raf, HUGE_PAGE_SIZE, 3 * HUGE_PAGE_SIZE);
                    assertEquals(3 * HUGE_PAGE_SIZE, raf.length(), initialiser.toString());
                    assertThrows(IllegalArgumentException.class, () -> provisioner.extend(lock, raf,
                            3 * HUGE_PAGE_SIZE, 3 * HUGE_PAGE_SIZE + 4096), initialiser.toString());
                    assertEquals(3 * HUGE_PAGE_SIZE, raf.length(), initialiser.toString());
                } finally {
                    lock.unlock();
                }
            }
        }
    }

    @Test
    void customHookIsInvokedOnHugetlbfs() throws IOException {
        final List<Long> sizes = new ArrayList<>();
        final PreAccessHook hook = new PreAccessHook() {
            @Override
            public void onExtend(final File file, final FileChannel channel, final long size) {
                sizes.add(size);
            }
        };
        final File file = tempDir.resolve("custom.map").toFile();
        final FileProvisioner provisioner = provisioning(accessMode -> hook, HUGE_PAGE_SIZE, ZeroFillMode.AUTO)
                .forFile(file, READ_WRITE, HUGE_PAGE_SIZE, HugePageAdvisor.NONE);
        try (final RandomAccessFile raf = new RandomAccessFile(file, "rw");
             final LockFile lock = LockFile.openReadWrite(LockFile.fileFor(file))) {
            lock.lock();
            try {
                provisioner.open(lock, raf);
                provisioner.extend(lock, raf, HUGE_PAGE_SIZE, 2 * HUGE_PAGE_SIZE);
                assertEquals(List.of(HUGE_PAGE_SIZE, 2 * HUGE_PAGE_SIZE), sizes);
                assertEquals(2 * HUGE_PAGE_SIZE, raf.length());
            } finally {
                lock.unlock();
            }
        }
    }

    @Test
    void fileOpenedWithoutLockFileIsCheckedOnly() throws IOException {
        final File file = tempDir.resolve("checked.map").toFile();
        final FileProvisioner provisioner = provisioning(FileInitialiser.ZERO, 2 * HUGE_PAGE_SIZE, ZeroFillMode.AUTO)
                .forFile(file, READ_ONLY, 0, HugePageAdvisor.NONE);
        try (final RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
            raf.setLength(HUGE_PAGE_SIZE);
            assertThrows(IllegalArgumentException.class, () -> provisioner.open(null, raf), "too short");
            raf.setLength(2 * HUGE_PAGE_SIZE);
            provisioner.open(null, raf);
            assertThrows(IllegalStateException.class, () -> provisioner.extend(null, raf, 2 * HUGE_PAGE_SIZE,
                    3 * HUGE_PAGE_SIZE));
            assertEquals(2 * HUGE_PAGE_SIZE, raf.length());
        }
    }
}
