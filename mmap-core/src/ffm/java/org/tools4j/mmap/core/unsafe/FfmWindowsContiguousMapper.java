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
package org.tools4j.mmap.core.unsafe;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout.PathElement;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;
import java.nio.channels.FileChannel;
import org.tools4j.mmap.core.platform.OS;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * Maps segments contiguously through FFM downcalls to the Windows API, Windows 10 1803 or later; loaded by name by
 * {@link ContiguousMappings} on Java 22 or later only. A placeholder of the whole length is reserved with
 * {@code VirtualAlloc2} and split into one placeholder per segment, each then replaced by a view of a section mapped
 * with {@code MapViewOfFile3}: of the segment's file, or of the paging file for anonymous memory. Sections are closed
 * once mapped, the views keep them. Mapping captures the last error in a confined arena, which it allocates; unmapping
 * allocates nothing if successful.
 */
@Unsafe
final class FfmWindowsContiguousMapper implements ContiguousMapper {
    /** The allocation granularity of Windows, of the addresses and offsets of views */
    private static final int ALLOCATION_GRANULARITY = 64 * 1024;
    private static final long NULL = 0;
    private static final long INVALID_HANDLE_VALUE = -1;
    private static final int PAGE_NOACCESS = 0x01;
    private static final int PAGE_READONLY = 0x02;
    private static final int PAGE_READWRITE = 0x04;
    private static final int MEM_RESERVE = 0x2000;
    private static final int MEM_RELEASE = 0x8000;
    private static final int MEM_RESERVE_PLACEHOLDER = 0x40000;
    private static final int MEM_REPLACE_PLACEHOLDER = 0x4000;
    private static final int MEM_PRESERVE_PLACEHOLDER = 0x2;
    private static final String LAST_ERROR = "GetLastError";
    private static final StructLayout CALL_STATE_LAYOUT = Linker.Option.captureStateLayout();
    private static final VarHandle CALL_STATE_LAST_ERROR =
            CALL_STATE_LAYOUT.varHandle(PathElement.groupElement(LAST_ERROR));

    private final MethodHandle createFileMapping;
    private final MethodHandle virtualAlloc2;
    private final MethodHandle virtualFree;
    private final MethodHandle mapViewOfFile3;
    private final MethodHandle unmapViewOfFile;
    private final MethodHandle closeHandle;

    FfmWindowsContiguousMapper() {
        if (ADDRESS.byteSize() != Long.BYTES) {
            throw new UnsupportedOperationException("Contiguous mappings through FFM need a 64-bit platform");
        }
        if (!OS.WINDOWS) {
            throw new UnsupportedOperationException("Contiguous mappings through the Windows API need Windows");
        }
        final Linker linker = Linker.nativeLinker();
        final Linker.Option lastError = Linker.Option.captureCallState(LAST_ERROR);
        final SymbolLookup lookup = SymbolLookup.libraryLookup("KernelBase.dll", Arena.global())
                .or(SymbolLookup.libraryLookup("kernel32.dll", Arena.global()));
        //HANDLE CreateFileMappingW(HANDLE hFile, LPSECURITY_ATTRIBUTES attributes, DWORD protect,
        //DWORD maximumSizeHigh, DWORD maximumSizeLow, LPCWSTR name), pointers and handles passed as longs
        this.createFileMapping = linker.downcallHandle(find(lookup, "CreateFileMappingW"),
                FunctionDescriptor.of(JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_LONG),
                lastError);
        //PVOID VirtualAlloc2(HANDLE process, PVOID baseAddress, SIZE_T size, ULONG allocationType,
        //ULONG pageProtection, MEM_EXTENDED_PARAMETER *extendedParameters, ULONG parameterCount)
        this.virtualAlloc2 = linker.downcallHandle(find(lookup, "VirtualAlloc2"),
                FunctionDescriptor.of(JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_LONG,
                        JAVA_INT), lastError);
        //BOOL VirtualFree(LPVOID address, SIZE_T size, DWORD freeType)
        this.virtualFree = linker.downcallHandle(find(lookup, "VirtualFree"),
                FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_INT), lastError);
        //PVOID MapViewOfFile3(HANDLE fileMapping, HANDLE process, PVOID baseAddress, ULONG64 offset, SIZE_T viewSize,
        //ULONG allocationType, ULONG pageProtection, MEM_EXTENDED_PARAMETER *extendedParameters, ULONG parameterCount)
        this.mapViewOfFile3 = linker.downcallHandle(find(lookup, "MapViewOfFile3"),
                FunctionDescriptor.of(JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_INT,
                        JAVA_INT, JAVA_LONG, JAVA_INT), lastError);
        //BOOL UnmapViewOfFile(LPCVOID baseAddress)
        this.unmapViewOfFile = linker.downcallHandle(find(lookup, "UnmapViewOfFile"),
                FunctionDescriptor.of(JAVA_INT, JAVA_LONG));
        //BOOL CloseHandle(HANDLE object)
        this.closeHandle = linker.downcallHandle(find(lookup, "CloseHandle"),
                FunctionDescriptor.of(JAVA_INT, JAVA_LONG));
    }

    private static MemorySegment find(final SymbolLookup lookup, final String name) {
        return lookup.find(name).orElseThrow(() -> new UnsupportedOperationException(
                "Contiguous mappings through FFM need " + name + ", Windows 10 1803 or later"));
    }

    @Override
    public int granularity() {
        return ALLOCATION_GRANULARITY;
    }

    @Override
    public long map(final FileChannel[] channels, final long[] positions, final int count, final long segmentLength,
                    final boolean writable, final long alignment) throws IOException {
        final int protection = writable ? PAGE_READWRITE : PAGE_READONLY;
        try (final Arena arena = Arena.ofConfined()) {
            final MemorySegment callState = arena.allocate(CALL_STATE_LAYOUT);
            final long address = reservePlaceholders(callState, segmentLength, count);
            int views = 0;
            try {
                for (; views < count; views++) {
                    final long fileHandle = FileChannelInternals.nativeHandle(channels[views]);
                    final long section = createFileMapping(callState, fileHandle, protection, 0);
                    try {
                        mapView(callState, section, address + views * segmentLength, positions[views],
                                segmentLength, protection);
                    } finally {
                        closeHandle(section);
                    }
                }
            } catch (final IOException | RuntimeException | Error e) {
                releaseOnFailure(callState, address, segmentLength, count, views, e);
                throw e;
            }
            return address;
        }
    }

    @Override
    public long mapAnonymous(final long segmentLength, final int count, final long alignment) throws IOException {
        try (final Arena arena = Arena.ofConfined()) {
            final MemorySegment callState = arena.allocate(CALL_STATE_LAYOUT);
            final long section = createFileMapping(callState, INVALID_HANDLE_VALUE, PAGE_READWRITE, segmentLength);
            try {
                final long address = reservePlaceholders(callState, segmentLength, count);
                int views = 0;
                try {
                    for (; views < count; views++) {
                        mapView(callState, section, address + views * segmentLength, 0, segmentLength,
                                PAGE_READWRITE);
                    }
                } catch (final IOException | RuntimeException | Error e) {
                    releaseOnFailure(callState, address, segmentLength, count, views, e);
                    throw e;
                }
                return address;
            } finally {
                closeHandle(section);
            }
        }
    }

    @Override
    public void unmap(final long address, final long segmentLength, final int count) throws IOException {
        IOException failure = null;
        for (int i = 0; i < count; i++) {
            if (!unmapView(address + i * segmentLength) && failure == null) {
                failure = new IOException("UnmapViewOfFile of the view at address " + (address + i * segmentLength) +
                        " failed");
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    /** Reserves a placeholder of the whole length, split into one per segment */
    private long reservePlaceholders(final MemorySegment callState, final long segmentLength, final int count)
            throws IOException {
        final long length = count * segmentLength;
        final long address = virtualAlloc2(callState, length, MEM_RESERVE | MEM_RESERVE_PLACEHOLDER);
        if (address == NULL) {
            throw failure("VirtualAlloc2 reserving " + length + " bytes", callState);
        }
        int splits = 0;
        try {
            for (; splits < count - 1; splits++) {
                if (!virtualFree(callState, address + splits * segmentLength, segmentLength,
                        MEM_RELEASE | MEM_PRESERVE_PLACEHOLDER)) {
                    throw failure("VirtualFree splitting a placeholder", callState);
                }
            }
        } catch (final IOException | RuntimeException | Error e) {
            //placeholders split off so far, and the remainder
            for (int i = 0; i <= splits; i++) {
                releasePlaceholder(callState, address + i * segmentLength, e);
            }
            throw e;
        }
        return address;
    }

    private void mapView(final MemorySegment callState, final long section, final long address, final long position,
                         final long length, final int protection) throws IOException {
        if (mapViewOfFile3(callState, section, address, position, length, protection) != address) {
            throw failure("MapViewOfFile3 of " + length + " bytes at file position " + position, callState);
        }
    }

    /** Unmaps the views mapped so far and releases the placeholders still unmapped */
    private void releaseOnFailure(final MemorySegment callState, final long address, final long segmentLength,
                                  final int count, final int views, final Throwable failure) {
        for (int i = 0; i < count; i++) {
            final long segment = address + i * segmentLength;
            if (i < views) {
                if (!unmapView(segment)) {
                    failure.addSuppressed(new IOException("UnmapViewOfFile of the view at address " + segment +
                            " failed"));
                }
            } else {
                releasePlaceholder(callState, segment, failure);
            }
        }
    }

    private void releasePlaceholder(final MemorySegment callState, final long address, final Throwable failure) {
        if (!virtualFree(callState, address, 0, MEM_RELEASE)) {
            failure.addSuppressed(failure("VirtualFree releasing a placeholder", callState));
        }
    }

    private long createFileMapping(final MemorySegment callState, final long fileHandle, final int protection,
                                   final long maximumSize) throws IOException {
        final long section;
        try {
            section = (long) createFileMapping.invokeExact(callState, fileHandle, NULL, protection,
                    (int) (maximumSize >>> 32), (int) maximumSize, NULL);
        } catch (final Throwable t) {
            throw nativeCallFailed("CreateFileMappingW", t);
        }
        if (section == NULL) {
            throw failure("CreateFileMappingW", callState);
        }
        return section;
    }

    private long virtualAlloc2(final MemorySegment callState, final long size, final int allocationType) {
        try {
            return (long) virtualAlloc2.invokeExact(callState, NULL, NULL, size, allocationType, PAGE_NOACCESS,
                    NULL, 0);
        } catch (final Throwable t) {
            throw nativeCallFailed("VirtualAlloc2", t);
        }
    }

    private boolean virtualFree(final MemorySegment callState, final long address, final long size,
                                final int freeType) {
        try {
            return (int) virtualFree.invokeExact(callState, address, size, freeType) != 0;
        } catch (final Throwable t) {
            throw nativeCallFailed("VirtualFree", t);
        }
    }

    private long mapViewOfFile3(final MemorySegment callState, final long section, final long address,
                                final long offset, final long size, final int protection) {
        try {
            return (long) mapViewOfFile3.invokeExact(callState, section, NULL, address, offset, size,
                    MEM_REPLACE_PLACEHOLDER, protection, NULL, 0);
        } catch (final Throwable t) {
            throw nativeCallFailed("MapViewOfFile3", t);
        }
    }

    private boolean unmapView(final long address) {
        try {
            return (int) unmapViewOfFile.invokeExact(address) != 0;
        } catch (final Throwable t) {
            throw nativeCallFailed("UnmapViewOfFile", t);
        }
    }

    private void closeHandle(final long handle) {
        try {
            //closing a section mapped already, the views keep it, nothing to lose if it fails
            final int ignored = (int) closeHandle.invokeExact(handle);
        } catch (final Throwable t) {
            throw nativeCallFailed("CloseHandle", t);
        }
    }

    private static IOException failure(final String call, final MemorySegment callState) {
        return new IOException(call + " failed with error " + (int) CALL_STATE_LAST_ERROR.get(callState, 0L));
    }

    private static RuntimeException nativeCallFailed(final String call, final Throwable t) {
        if (t instanceof RuntimeException) {
            return (RuntimeException) t;
        }
        if (t instanceof Error) {
            throw (Error) t;
        }
        return new IllegalStateException(call + " failed: " + t, t);
    }
}
