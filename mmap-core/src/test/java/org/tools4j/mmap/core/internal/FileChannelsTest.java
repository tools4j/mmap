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
import org.junit.jupiter.api.io.TempDir;
import org.tools4j.mmap.core.buffer.MemoryBufferFlyweight;
import org.tools4j.mmap.core.buffer.MemoryBuffers;
import org.tools4j.mmap.core.unsafe.UnsafeAccess;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileChannel.MapMode;
import java.nio.file.Files;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit test for {@link FileChannels}.
 */
class FileChannelsTest {

    private static final int LENGTH = UnsafeAccess.pageSize();

    @TempDir
    Path tempDir;

    private Path file() throws IOException {
        final byte[] bytes = new byte[LENGTH];
        bytes[0] = 1;
        return Files.write(tempDir.resolve("channels.map"), bytes);
    }

    private static byte writeAndReadThroughMapping(final Path path, final MapMode mode) throws IOException {
        try (final RandomAccessFile raf = new RandomAccessFile(path.toFile(), "rw");
             final FileChannel channel = raf.getChannel()) {
            final long address = FileChannels.map(channel, mode, 0, LENGTH);
            try {
                final MemoryBufferFlyweight buffer = MemoryBuffers.flyweight();
                buffer.wrap(address, LENGTH);
                buffer.putByte(0, (byte) 2);
                return buffer.getByte(0);
            } finally {
                FileChannels.unmap(address, LENGTH);
            }
        }
    }

    @Test
    void mapAndUnmapCountBytesAndMappings() throws IOException {
        final Path path = file();
        try (final RandomAccessFile raf = new RandomAccessFile(path.toFile(), "rw");
             final FileChannel channel = raf.getChannel()) {
            final long bytes = FileChannels.mappedBytes();
            final long count = FileChannels.mappingCount();
            final long address = FileChannels.map(channel, MapMode.READ_WRITE, 0, LENGTH);
            assertEquals(bytes + LENGTH, FileChannels.mappedBytes());
            assertEquals(count + 1, FileChannels.mappingCount());
            FileChannels.unmap(address, LENGTH);
            assertEquals(bytes, FileChannels.mappedBytes());
            assertEquals(count, FileChannels.mappingCount());
        }
    }

    @Test
    void failedMapCountsNothing() throws IOException {
        final Path path = file();
        try (final RandomAccessFile raf = new RandomAccessFile(path.toFile(), "r");
             final FileChannel channel = raf.getChannel()) {
            final long bytes = FileChannels.mappedBytes();
            final long count = FileChannels.mappingCount();
            assertThrows(UncheckedIOException.class, () -> FileChannels.map(channel, MapMode.READ_WRITE, 0, LENGTH));
            assertEquals(bytes, FileChannels.mappedBytes());
            assertEquals(count, FileChannels.mappingCount());
        }
    }

    @Test
    void readWriteMappingWritesToFile() throws IOException {
        final Path path = file();
        assertEquals(2, writeAndReadThroughMapping(path, MapMode.READ_WRITE));
        assertEquals(2, Files.readAllBytes(path)[0]);
    }

    @Test
    void forceWritesModifiedRangeAnywhereInMapping() throws IOException {
        final Path path = file();
        try (final RandomAccessFile raf = new RandomAccessFile(path.toFile(), "rw");
             final FileChannel channel = raf.getChannel()) {
            raf.setLength(2L * LENGTH);
            final long address = FileChannels.map(channel, MapMode.READ_WRITE, 0, 2L * LENGTH);
            try {
                final MemoryBufferFlyweight buffer = MemoryBuffers.flyweight();
                buffer.wrap(address, 2 * LENGTH);
                buffer.putByte(LENGTH - 1, (byte) 3);
                buffer.putByte(LENGTH, (byte) 4);
                //unaligned, spanning both pages
                FileChannels.force(null, channel, address + LENGTH - 1, 2);
                FileChannels.force(null, channel, address, 2L * LENGTH);
                FileChannels.force(null, channel, address + 7, 0);
            } finally {
                FileChannels.unmap(address, 2L * LENGTH);
            }
        }
        final byte[] content = Files.readAllBytes(path);
        assertEquals(3, content[LENGTH - 1]);
        assertEquals(4, content[LENGTH]);
    }

    @Test
    void forceCountsSyncsInLockFileWhileHandlesAreOpen() throws IOException {
        final Path path = file();
        final File lockFile = LockFile.fileFor(path.toFile());
        try (final RandomAccessFile raf = new RandomAccessFile(path.toFile(), "rw");
             final FileChannel channel = raf.getChannel()) {
            final long address = FileChannels.map(channel, MapMode.READ_WRITE, 0, LENGTH);
            try {
                try (final LockFile lock = LockFile.openReadWrite(lockFile);
                     final LockFile other = LockFile.openReadWrite(lockFile)) {
                    assertEquals(0, other.syncCount());
                    FileChannels.force(lock, channel, address, LENGTH);
                    FileChannels.force(null, channel, address, LENGTH);
                    FileChannels.force(lock, channel, address, LENGTH);
                    assertEquals(2, other.syncCount());
                }
                try (final LockFile reopened = LockFile.openReadWrite(lockFile)) {
                    assertEquals(0, reopened.syncCount());
                }
            } finally {
                FileChannels.unmap(address, LENGTH);
            }
        }
    }

    @Test
    void forceOfReadOnlyMappingSucceeds() throws IOException {
        final Path path = file();
        try (final RandomAccessFile raf = new RandomAccessFile(path.toFile(), "r");
             final FileChannel channel = raf.getChannel()) {
            final long address = FileChannels.map(channel, MapMode.READ_ONLY, 0, LENGTH);
            try {
                FileChannels.force(null, channel, address, LENGTH);
            } finally {
                FileChannels.unmap(address, LENGTH);
            }
        }
    }

    @Test
    void forceAllocatesNothing() throws IOException {
        final com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();//guaranteed on HotSpot
        final Path path = file();
        try (final RandomAccessFile raf = new RandomAccessFile(path.toFile(), "rw");
             final FileChannel channel = raf.getChannel()) {
            final long address = FileChannels.map(channel, MapMode.READ_WRITE, 0, LENGTH);
            try {
                final int cycles = 1000;
                for (int i = 0; i < cycles; i++) {
                    FileChannels.force(null, channel, address, LENGTH);
                }
                final long before = threads.getCurrentThreadAllocatedBytes();
                for (int i = 0; i < cycles; i++) {
                    FileChannels.force(null, channel, address, LENGTH);
                }
                final long allocated = threads.getCurrentThreadAllocatedBytes() - before;
                //NOTE: tolerate sporadic bytes as in LockFileTest.lockAndUnlockAllocateNothing
                assertTrue(allocated < cycles, "allocated " + allocated + " bytes in " + cycles + " cycles");
            } finally {
                FileChannels.unmap(address, LENGTH);
            }
        }
    }

    @Test
    void forceDirectorySyncsExistingDirectoryAndFailsForMissingOne() {
        FileChannels.forceDirectory(tempDir.toFile());
        final File missing = tempDir.resolve("missing").toFile();
        if (OS.WINDOWS) {
            FileChannels.forceDirectory(missing);//does nothing
        } else {
            assertThrows(UncheckedIOException.class, () -> FileChannels.forceDirectory(missing));
        }
    }

    /** The result of allocating natively in this JVM: tests run with native access enabled */
    static FileAllocation expectedAllocation() {
        if (Runtime.version().feature() < 22) {
            return FileAllocation.JDK_UNSUPPORTED;
        }
        return OS.LINUX ? FileAllocation.ALLOCATED : FileAllocation.PLATFORM_UNSUPPORTED;
    }

    @Test
    void allocateExtendsFileWithSpaceReadingAsZeroWhereSupported() throws IOException {
        final Path path = file();
        try (final RandomAccessFile raf = new RandomAccessFile(path.toFile(), "rw")) {
            for (final boolean withoutNativeAccess : new boolean[]{false, true}) {
                final long size = raf.length();
                final FileAllocation allocation = FileChannels.allocate(raf.getFD(), size, LENGTH,
                        withoutNativeAccess);
                assertEquals(expectedAllocation(), allocation, "withoutNativeAccess=" + withoutNativeAccess);
                assertEquals(allocation == FileAllocation.ALLOCATED ? size + LENGTH : size, raf.length());
            }
        }
        final byte[] content = Files.readAllBytes(path);
        assertEquals(1, content[0], "existing content kept");
        for (int i = 1; i < content.length; i++) {
            if (content[i] != 0) {
                assertEquals(0, content[i], "byte at position " + i);
            }
        }
    }

    @Test
    void fileIdIsKeptByRenameAndNewForCopy() throws IOException {
        final Path path = file();
        final long id = fileId(path);
        assertEquals(id, fileId(path), "same file");
        if (!OS.WINDOWS) {
            assertEquals(Files.getAttribute(path, "unix:ino"), id, "inode");
        }
        final Path renamed = Files.move(path, tempDir.resolve("renamed.map"));
        assertEquals(id, fileId(renamed), "renamed");
        final Path copy = Files.copy(renamed, tempDir.resolve("copy.map"));
        assertNotEquals(id, fileId(copy), "copy");
    }

    @Test
    void birthTimeIsKeptByRenameAndNewForFileCreatedWhereOneWasDeleted() throws Exception {
        final Path path = file();
        final long birthTime = birthTime(path);
        if (!OS.LINUX || Runtime.version().feature() < 22) {
            assertEquals(FileIdentity.UNKNOWN_BIRTH_TIME, birthTime, "not read");
            return;
        }
        if (birthTime == FileIdentity.UNKNOWN_BIRTH_TIME) {
            return;//not recorded by the file system of the temp directory
        }
        final Path renamed = Files.move(path, tempDir.resolve("renamed.map"));
        assertEquals(birthTime, birthTime(renamed), "renamed");
        Files.delete(renamed);
        Thread.sleep(20);//file system timestamps may be as coarse as the 10 ms of a kernel tick
        assertNotEquals(birthTime, birthTime(file()), "new file, possibly reusing the inode");
    }

    private static long birthTime(final Path path) throws IOException {
        try (final FileChannel channel = FileChannel.open(path)) {
            return FileChannels.birthTime(channel);
        }
    }

    private static long fileId(final Path path) throws IOException {
        try (final FileChannel channel = FileChannel.open(path)) {
            return FileChannels.fileId(channel);
        }
    }

    @Test
    void privateMappingIsCopyOnWrite() throws IOException {
        final Path path = file();
        assertEquals(2, writeAndReadThroughMapping(path, MapMode.PRIVATE));
        assertEquals(1, Files.readAllBytes(path)[0], "private mapping does not write through to the file");
    }

    @Test
    void fileSystemWithoutNativeAllocationIsRememberedForTheLockFile() throws IOException {
        final AtomicInteger calls = new AtomicInteger();
        final FileChannels.Allocation unsupported = (fd, position, length, withoutNativeAccess) -> {
            calls.incrementAndGet();
            return FileAllocation.FILE_SYSTEM_UNSUPPORTED;
        };
        try (final RandomAccessFile data = new RandomAccessFile(dataFile(), "rw");
             final LockFile lock1 = LockFile.openReadWrite(lockFile());
             final LockFile lock2 = LockFile.openReadWrite(lockFile())) {
            final FileChannel channel = data.getChannel();
            lock1.lock();
            try {
                assertEquals(FileAllocation.FILE_SYSTEM_UNSUPPORTED,
                        FileChannels.allocate(lock1, channel, 0, LENGTH, false, unsupported));
                assertEquals(FileAllocation.SKIPPED,
                        FileChannels.allocate(lock1, channel, 0, LENGTH, false, unsupported));
            } finally {
                lock1.unlock();
            }
            lock2.lock();
            try {
                assertEquals(FileAllocation.SKIPPED,
                        FileChannels.allocate(lock2, channel, 0, LENGTH, true, unsupported),
                        "shared by the handles of the lock file");
            } finally {
                lock2.unlock();
            }
        }
        assertEquals(1, calls.get(), "allocation attempts");
    }

    @Test
    void allocateWithLockAllocatesNothing() throws IOException {
        final com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();//guaranteed on HotSpot
        final int cycles = 10_000;
        final File dataFile = dataFile();
        try (final RandomAccessFile data = new RandomAccessFile(dataFile, "rw");
             final LockFile lock = LockFile.openReadWrite(lockFile())) {
            final FileChannel channel = data.getChannel();
            lock.lock();
            try {
                for (int i = 0; i < cycles; i++) {
                    allocate(lock, channel);
                }
                final long before = threads.getCurrentThreadAllocatedBytes();
                for (int i = 0; i < cycles; i++) {
                    allocate(lock, channel);
                }
                final long allocated = threads.getCurrentThreadAllocatedBytes() - before;
                //NOTE: tolerate sporadic bytes as in LockFileTest.lockAndUnlockAllocateNothing
                assertTrue(allocated < cycles, "allocated " + allocated + " bytes in " + cycles + " cycles");
            } finally {
                lock.unlock();
            }
        }
        assertEquals(expectedAllocation() == FileAllocation.ALLOCATED ? LENGTH : 0, dataFile.length());
    }

    private static void allocate(final LockFile lock, final FileChannel channel) throws IOException {
        final FileAllocation allocation = FileChannels.allocate(lock, channel, 0, LENGTH, false);
        if (allocation != expectedAllocation()) {
            assertEquals(expectedAllocation(), allocation);
        }
    }

    private File dataFile() {
        return tempDir.resolve("allocate.mmq").toFile();
    }

    private File lockFile() {
        return LockFile.fileFor(dataFile());
    }
}
