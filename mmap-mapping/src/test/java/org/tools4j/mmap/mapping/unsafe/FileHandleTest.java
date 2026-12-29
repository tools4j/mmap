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
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.api.io.TempDir;
import org.tools4j.mmap.core.base.Describable;
import org.tools4j.mmap.core.base.ErrorListener;
import org.tools4j.mmap.core.base.LifecycleListener;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.api.FileInitialiser;
import org.tools4j.mmap.mapping.api.PreAccessHook;
import org.tools4j.mmap.mapping.config.ZeroFillMethod;

import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.condition.OS.WINDOWS;
import static org.tools4j.mmap.mapping.impl.Constants.REGION_SIZE_GRANULARITY;

/**
 * Unit test for {@link FileHandle} with the standard and custom {@link FileInitialiser file initialisers}.
 */
class FileHandleTest {

    private static final int SIZE = 4 * (int) REGION_SIZE_GRANULARITY;
    private static final Describable OWNER = sb -> sb.append("FileHandleTest");
    private static final byte[] EXISTING_CONTENT = {1, 2, 3, 4, 5, 6, 7, 8};

    @TempDir
    Path tempDir;

    private Path path;

    private FileHandle fileHandle(final AccessMode accessMode, final FileInitialiser initialiser, final long minSize) {
        return fileHandle(accessMode, initialiser, minSize, ZeroFillMethod.WRITE, ErrorListener.NO_OP);
    }

    private FileHandle fileHandle(final AccessMode accessMode, final FileInitialiser initialiser, final long minSize,
                                  final ZeroFillMethod zeroFillMethod, final ErrorListener errorListener) {
        path = tempDir.resolve("handle.map");
        return new FileHandle(OWNER, accessMode, path.toFile(), FileHandle.lockFileFor(accessMode, path.toFile()),
                initialiser, minSize, zeroFillMethod,
                LifecycleListener.NO_OP, errorListener);
    }

    private void writeExistingContent() throws IOException {
        Files.write(tempDir.resolve("handle.map"), EXISTING_CONTENT);
    }

    @Test
    void writableFileWithoutLockFileIsValidatedLikeReadOnlyFile() throws IOException {
        Files.write(tempDir.resolve("handle.map"), new byte[SIZE]);
        final List<AccessMode> hooksInvoked = new ArrayList<>();
        final FileInitialiser initialiser = accessMode -> new PreAccessHook() {
            @Override
            public void onOpen(final File file, final FileChannel channel, final long size) {
                hooksInvoked.add(accessMode);
            }
        };
        path = tempDir.resolve("handle.map");
        try (final FileHandle handle = new FileHandle(OWNER, AccessMode.READ_WRITE, path.toFile(), null, initialiser,
                SIZE, ZeroFillMethod.WRITE, LifecycleListener.NO_OP, ErrorListener.NO_OP)) {
            assertEquals(SIZE, fileSize(handle));
            assertEquals(List.of(AccessMode.READ_ONLY), hooksInvoked, "validated, not initialised");
            final IllegalStateException exception = assertThrows(IllegalStateException.class,
                    () -> handle.extendTo(2L * SIZE));
            assertTrue(exception.getMessage().startsWith("No lock file to extend file"), exception.getMessage());
        }
        assertEquals(SIZE, Files.size(path), "not extended");
        try (final FileHandle handle = new FileHandle(OWNER, AccessMode.READ_WRITE, path.toFile(), null, initialiser,
                2L * SIZE, ZeroFillMethod.WRITE, LifecycleListener.NO_OP, ErrorListener.NO_OP)) {
            assertThrows(IllegalArgumentException.class, handle::channelOrCreate, "shorter than min size");
        }
    }

    @Test
    void lazyExtendsFileWhenOpenedAndExtended() throws IOException {
        try (final FileHandle handle = fileHandle(AccessMode.READ_WRITE, FileInitialiser.LAZY, SIZE)) {
            assertEquals(SIZE, fileSize(handle));
            assertEquals(2L * SIZE, handle.extendTo(2L * SIZE));
            assertEquals(2L * SIZE, fileSize(handle));
        }
        assertFilled(Files.readAllBytes(path), 0, (byte) 0);
    }

    @Test
    @DisabledOnOs(value = WINDOWS, disabledReason = "allocated size measured with du")
    void lazyLeavesNewFileSpaceUnallocated() throws Exception {
        try (final FileHandle handle = fileHandle(AccessMode.READ_WRITE, FileInitialiser.LAZY, SIZE)) {
            handle.extendTo(2L * SIZE);
        }
        assertTrue(allocatedBytes(path) < SIZE, "allocated bytes: " + allocatedBytes(path));
    }

    @ParameterizedTest(name = "zeroFill={0}")
    @EnumSource(ZeroFillMethod.class)
    @DisabledOnOs(value = WINDOWS, disabledReason = "allocated size measured with du")
    void zeroAllocatesNewFileSpace(final ZeroFillMethod zeroFillMethod) throws Exception {
        final List<String> warnings = new ArrayList<>();
        final ErrorListener errorListener = new ErrorListener() {
            @Override
            public void onWarning(final Describable source, final CharSequence message) {
                warnings.add(message.toString());
            }
        };
        try (final FileHandle handle = fileHandle(AccessMode.READ_WRITE, FileInitialiser.ZERO, SIZE, zeroFillMethod,
                errorListener)) {
            handle.extendTo(2L * SIZE);
        }
        assertEquals(2L * SIZE, Files.size(path));
        assertTrue(allocatedBytes(path) >= 2L * SIZE, "allocated bytes: " + allocatedBytes(path));
        assertFilled(Files.readAllBytes(path), 0, (byte) 0);
        if (zeroFillMethod != ZeroFillMethod.FALLOCATE) {//warns once per JVM if unsupported, so maybe in another test
            assertEquals(List.of(), warnings);
        }
    }

    @Test
    void minusOneFillsNewFileSpaceKeepingExistingContent() throws IOException {
        writeExistingContent();
        try (final FileHandle handle = fileHandle(AccessMode.READ_WRITE, FileInitialiser.MINUS_ONE, SIZE)) {
            assertEquals(SIZE, fileSize(handle));
            handle.extendTo(2L * SIZE);
        }
        final byte[] content = Files.readAllBytes(path);
        assertEquals(2L * SIZE, content.length);
        assertEquals(Arrays.toString(EXISTING_CONTENT),
                Arrays.toString(Arrays.copyOf(content, EXISTING_CONTENT.length)));
        assertFilled(content, EXISTING_CONTENT.length, (byte) -1);
    }

    @Test
    void extendNeverShrinksFileAndReturnsLargerSize() throws IOException {
        try (final FileHandle handle = fileHandle(AccessMode.READ_WRITE, FileInitialiser.ZERO, 2L * SIZE)) {
            assertEquals(2L * SIZE, handle.extendTo(SIZE));
            assertEquals(2L * SIZE, fileSize(handle));
        }
    }

    @Test
    void readOnlyFileSmallerThanMinSizeIsRejectedAndNotModified() throws IOException {
        writeExistingContent();
        try (final FileHandle handle = fileHandle(AccessMode.READ_ONLY, FileInitialiser.ZERO, SIZE)) {
            assertThrows(IllegalArgumentException.class, handle::channelIfExists);
        }
        assertEquals(EXISTING_CONTENT.length, Files.size(path));
    }

    @Test
    void channelIfExistsOpensExistingFileAsItIs() throws IOException {
        final List<String> calls = new ArrayList<>();
        final FileInitialiser initialiser = accessMode -> new PreAccessHook() {
            @Override
            public void onOpen(final File file, final FileChannel channel, final long size) {
                calls.add("open:" + size);
            }

            @Override
            public void onExtend(final File file, final FileChannel channel, final long size) {
                calls.add("extend:" + size);
            }
        };
        try (final FileHandle handle = fileHandle(AccessMode.READ_WRITE, initialiser, SIZE)) {
            Files.write(path, EXISTING_CONTENT);
            final FileChannel channel = handle.channelIfExists();
            assertNotNull(channel);
            assertEquals(EXISTING_CONTENT.length, channel.size(), "not initialised");
            assertEquals(List.of(), calls, "no hook invoked");
            assertEquals(SIZE, handle.extendTo(SIZE));
            assertEquals(List.of("extend:" + SIZE), calls);
        }
        assertArrayEquals(EXISTING_CONTENT, Arrays.copyOf(Files.readAllBytes(path), EXISTING_CONTENT.length));
    }

    @Test
    void channelIfExistsNeverCreatesFile() {
        try (final FileHandle handle = fileHandle(AccessMode.READ_WRITE, FileInitialiser.ZERO, SIZE)) {
            assertNull(handle.channelIfExists());
            assertFalse(Files.exists(path));
            assertNotNull(handle.channelOrCreate(), "created by channelOrCreate()");
            assertTrue(Files.exists(path));
        }
    }

    @Test
    void closedHandleThrowsAlreadyClosed() {
        final FileHandle handle = fileHandle(AccessMode.READ_WRITE, FileInitialiser.ZERO, SIZE);
        handle.channelOrCreate();
        assertTrue(handle.closeIfOpen());
        assertFalse(handle.closeIfOpen());
        assertTrue(handle.isClosed());
        assertThrows(IllegalStateException.class, handle::channelOrCreate);
        assertThrows(IllegalStateException.class, () -> handle.extendTo(2L * SIZE));
    }

    @Test
    void closeWhileOpeningClosesOpenedFileAndThrowsAlreadyClosed() {
        final AtomicReference<FileHandle> handle = new AtomicReference<>();
        final AtomicReference<FileChannel> openedChannel = new AtomicReference<>();
        final FileInitialiser closingInitialiser = accessMode -> new PreAccessHook() {
            @Override
            public void onOpen(final File file, final FileChannel channel, final long size) {
                openedChannel.set(channel);
                assertFalse(handle.get().closeIfOpen(), "closed before opened");
            }

            @Override
            public void onExtend(final File file, final FileChannel channel, final long size) {
            }
        };
        handle.set(fileHandle(AccessMode.READ_WRITE, closingInitialiser, SIZE));
        assertThrows(IllegalStateException.class, handle.get()::channelOrCreate);
        assertTrue(handle.get().isClosed());
        assertFalse(openedChannel.get().isOpen(), "opened channel closed");
    }

    @Test
    void hookForAccessModeIsInvokedWhenOpenedAndExtendedWhileFileIsShort() throws IOException {
        final List<String> calls = new ArrayList<>();
        final FileInitialiser initialiser = accessMode -> {
            calls.add("hook:" + accessMode);
            return new PreAccessHook() {
                @Override
                public void onOpen(final File file, final FileChannel channel, final long size) {
                    calls.add("open:" + size);
                }

                @Override
                public void onExtend(final File file, final FileChannel channel, final long size) {
                    calls.add("extend:" + size);
                }
            };
        };
        try (final FileHandle handle = fileHandle(AccessMode.READ_WRITE, initialiser, SIZE)) {
            handle.channelOrCreate();
            handle.extendTo(2L * SIZE);
            handle.extendTo(SIZE);
            assertEquals(2L * SIZE, fileSize(handle));
        }
        assertEquals(List.of("hook:READ_WRITE", "open:" + SIZE, "extend:" + 2L * SIZE), calls);
    }

    private static long fileSize(final FileHandle handle) throws IOException {
        return handle.channelOrCreate().size();
    }

    private static void assertFilled(final byte[] content, final int from, final byte value) {
        for (int i = from; i < content.length; i++) {
            if (content[i] != value) {
                assertEquals(value, content[i], "byte at position " + i);
            }
        }
    }

    private static long allocatedBytes(final Path path) throws Exception {
        final Process process = new ProcessBuilder("du", "-k", path.toString()).start();
        final String output = new String(process.getInputStream().readAllBytes()).trim();
        assertEquals(0, process.waitFor(), "du exit code");
        return 1024L * Long.parseLong(output.split("\\s+")[0]);
    }
}
