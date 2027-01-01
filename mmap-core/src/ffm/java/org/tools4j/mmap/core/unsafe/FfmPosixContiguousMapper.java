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
package org.tools4j.mmap.core.unsafe;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout.PathElement;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;
import java.nio.channels.FileChannel;
import org.tools4j.mmap.core.platform.OS;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * Maps segments contiguously through FFM downcalls to the C library on 64-bit Linux and macOS; loaded by name by
 * {@link ContiguousMappings} on Java 22 or later only. A range of address space is reserved with {@code PROT_NONE},
 * aligned by trimming a longer reservation, and each segment is mapped over its part of it with {@code MAP_FIXED},
 * so that no other mapping can take the address space in between. Anonymous memory is a {@code memfd_create} file on
 * Linux, mapped like a file and closed once mapped, and memory of {@code mach_vm_allocate} remapped with
 * {@code mach_vm_remap} on macOS. Mapping and unmapping files allocate nothing if successful: the downcalls without
 * errno capture are tried first, only a failing one is repeated with errno capture, in a confined arena. Anonymous
 * memory is mapped once per buffer, in a confined arena per call.
 */
@Unsafe
final class FfmPosixContiguousMapper implements ContiguousMapper {
    private static final int PROT_NONE = 0;
    private static final int PROT_READ = 1;
    private static final int PROT_WRITE = 2;
    private static final int MAP_SHARED = 1;
    private static final int MAP_PRIVATE = 2;
    private static final int MAP_FIXED = 0x10;
    private static final int MAP_ANONYMOUS = OS.MAC ? 0x1000 : 0x20;
    private static final long MAP_FAILED = -1;
    //Linux memfd_create flags
    private static final int MFD_CLOEXEC = 1;
    private static final int MFD_HUGETLB = 4;
    private static final int MFD_HUGE_SHIFT = 26;
    //macOS mach_vm flags
    private static final int VM_FLAGS_FIXED = 0;
    private static final int VM_FLAGS_OVERWRITE = 0x4000;
    private static final int VM_INHERIT_COPY = 1;
    private static final int KERN_SUCCESS = 0;
    private static final String ERRNO = "errno";
    private static final StructLayout CALL_STATE_LAYOUT = Linker.Option.captureStateLayout();
    private static final VarHandle CALL_STATE_ERRNO = CALL_STATE_LAYOUT.varHandle(PathElement.groupElement(ERRNO));

    private final int granularity;
    private final MethodHandle mmap;
    private final MethodHandle mmapCapturingErrno;
    private final MethodHandle munmap;
    private final MethodHandle munmapCapturingErrno;
    private final MethodHandle close;
    /** Linux only, null on macOS */
    private final MethodHandle memfdCreate;
    private final MethodHandle ftruncate;
    /** macOS only, null on Linux */
    private final MethodHandle machVmAllocate;
    private final MethodHandle machVmRemap;
    private final int machTaskSelf;

    FfmPosixContiguousMapper() {
        if (ADDRESS.byteSize() != Long.BYTES) {
            throw new UnsupportedOperationException("Contiguous mappings through FFM need a 64-bit platform");
        }
        if (!OS.LINUX && !OS.MAC) {
            throw new UnsupportedOperationException("Contiguous mappings through POSIX need Linux or macOS");
        }
        final Linker linker = Linker.nativeLinker();
        final Linker.Option errno = Linker.Option.captureCallState(ERRNO);
        //int getpagesize(void)
        this.granularity = pageSize(linker.downcallHandle(find(linker, "getpagesize"),
                FunctionDescriptor.of(JAVA_INT)));
        //void *mmap(void *addr, size_t length, int prot, int flags, int fd, off_t offset), pointers passed as longs
        final FunctionDescriptor mmapDescriptor = FunctionDescriptor.of(JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_INT,
                JAVA_INT, JAVA_INT, JAVA_LONG);
        this.mmap = linker.downcallHandle(find(linker, "mmap"), mmapDescriptor);
        this.mmapCapturingErrno = linker.downcallHandle(find(linker, "mmap"), mmapDescriptor, errno);
        //int munmap(void *addr, size_t length)
        final FunctionDescriptor munmapDescriptor = FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_LONG);
        this.munmap = linker.downcallHandle(find(linker, "munmap"), munmapDescriptor);
        this.munmapCapturingErrno = linker.downcallHandle(find(linker, "munmap"), munmapDescriptor, errno);
        //int close(int fd)
        this.close = linker.downcallHandle(find(linker, "close"), FunctionDescriptor.of(JAVA_INT, JAVA_INT));
        if (OS.LINUX) {
            //int memfd_create(const char *name, unsigned int flags)
            this.memfdCreate = linker.downcallHandle(find(linker, "memfd_create"), FunctionDescriptor.of(JAVA_INT,
                    ADDRESS, JAVA_INT), errno);
            //int ftruncate(int fd, off_t length)
            this.ftruncate = linker.downcallHandle(find(linker, "ftruncate"), FunctionDescriptor.of(JAVA_INT,
                    JAVA_INT, JAVA_LONG), errno);
            this.machVmAllocate = null;
            this.machVmRemap = null;
            this.machTaskSelf = 0;
        } else {
            this.memfdCreate = null;
            this.ftruncate = null;
            //kern_return_t mach_vm_allocate(vm_map_t target, mach_vm_address_t *address, mach_vm_size_t size,
            //int flags)
            this.machVmAllocate = linker.downcallHandle(find(linker, "mach_vm_allocate"),
                    FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, JAVA_LONG, JAVA_INT));
            //kern_return_t mach_vm_remap(vm_map_t target, mach_vm_address_t *target_address, mach_vm_size_t size,
            //mach_vm_offset_t mask, int flags, vm_map_t src_task, mach_vm_address_t src_address, boolean_t copy,
            //vm_prot_t *cur_protection, vm_prot_t *max_protection, vm_inherit_t inheritance)
            this.machVmRemap = linker.downcallHandle(find(linker, "mach_vm_remap"),
                    FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, JAVA_LONG, JAVA_LONG, JAVA_INT, JAVA_INT,
                            JAVA_LONG, JAVA_INT, ADDRESS, ADDRESS, JAVA_INT));
            //mach_task_self() is a macro reading the global mach_task_self_
            this.machTaskSelf = find(linker, "mach_task_self_").reinterpret(JAVA_INT.byteSize()).get(JAVA_INT, 0);
        }
    }

    private static int pageSize(final MethodHandle getpagesize) {
        try {
            return (int) getpagesize.invokeExact();
        } catch (final Throwable e) {
            throw new IllegalStateException("Failed to get the page size", e);
        }
    }

    private static MemorySegment find(final Linker linker, final String name) {
        return linker.defaultLookup().find(name).orElseThrow(() -> new UnsupportedOperationException(
                "Contiguous mappings through FFM need " + name + ", not found in the C library"));
    }

    @Override
    public int granularity() {
        return granularity;
    }

    @Override
    public long map(final FileChannel[] channels, final long[] positions, final int count, final long segmentLength,
                    final boolean writable, final long alignment) throws IOException {
        final int prot = writable ? PROT_READ | PROT_WRITE : PROT_READ;
        final long address = reserve(count * segmentLength, alignment);
        try {
            for (int i = 0; i < count; i++) {
                final int fd = (int) FileChannelInternals.nativeHandle(channels[i]);
                mapFixed(address + i * segmentLength, segmentLength, prot, fd, positions[i]);
            }
        } catch (final IOException | RuntimeException | Error e) {
            unmapOnFailure(address, count * segmentLength, e);
            throw e;
        }
        return address;
    }

    @Override
    public long mapAnonymous(final long segmentLength, final int count, final long alignment) throws IOException {
        try (final Arena arena = Arena.ofConfined()) {
            final MemorySegment callState = arena.allocate(CALL_STATE_LAYOUT);
            return OS.LINUX ? mapMemoryFile(arena, callState, segmentLength, count, alignment)
                    : mapMachMemory(arena, segmentLength, count, alignment);
        }
    }

    private long mapMemoryFile(final Arena arena, final MemorySegment callState, final long segmentLength,
                               final int count, final long alignment) throws IOException {
        final int hugePages = alignment > granularity
                ? MFD_HUGETLB | (Long.numberOfTrailingZeros(alignment) << MFD_HUGE_SHIFT) : 0;
        final int fd = memfdCreate(callState, arena.allocateFrom("mmap-contiguous"), MFD_CLOEXEC | hugePages);
        if (fd < 0) {
            throw failure("memfd_create", callState);
        }
        //the mappings keep the memory, the descriptor is closed once mapped
        try {
            if (ftruncate(callState, fd, segmentLength) != 0) {
                throw failure("ftruncate", callState);
            }
            final long address = reserve(count * segmentLength, alignment);
            try {
                for (int i = 0; i < count; i++) {
                    mapFixed(address + i * segmentLength, segmentLength, PROT_READ | PROT_WRITE, fd, 0);
                }
            } catch (final IOException | RuntimeException | Error e) {
                unmapOnFailure(address, count * segmentLength, e);
                throw e;
            }
            return address;
        } finally {
            close(fd);
        }
    }

    private long mapMachMemory(final Arena arena, final long segmentLength, final int count, final long alignment)
            throws IOException {
        final long address = reserve(count * segmentLength, alignment);
        try {
            final MemorySegment target = arena.allocate(JAVA_LONG);
            target.set(JAVA_LONG, 0, address);
            final int allocated = machVmAllocate(target, segmentLength);
            if (allocated != KERN_SUCCESS) {
                throw new IOException("mach_vm_allocate failed with kern_return_t " + allocated);
            }
            final MemorySegment protections = arena.allocate(JAVA_INT, 2);
            for (int i = 1; i < count; i++) {
                target.set(JAVA_LONG, 0, address + i * segmentLength);
                final int remapped = machVmRemap(target, segmentLength, address, protections);
                if (remapped != KERN_SUCCESS) {
                    throw new IOException("mach_vm_remap failed with kern_return_t " + remapped);
                }
            }
        } catch (final IOException | RuntimeException | Error e) {
            unmapOnFailure(address, count * segmentLength, e);
            throw e;
        }
        return address;
    }

    @Override
    public void unmap(final long address, final long segmentLength, final int count) throws IOException {
        munmap(address, count * segmentLength);
    }

    /** Reserves an aligned range of address space, inaccessible until mapped over */
    private long reserve(final long length, final long alignment) throws IOException {
        final long extra = alignment > granularity ? alignment : 0;
        final long reserved = mmap(0L, length + extra, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0L);
        final long aligned = (reserved + alignment - 1) & -alignment;
        try {
            if (aligned > reserved) {
                munmap(reserved, aligned - reserved);
            }
            final long tail = reserved + extra - aligned;
            if (tail > 0) {
                munmap(aligned + length, tail);
            }
        } catch (final IOException | RuntimeException | Error e) {
            unmapOnFailure(reserved, length + extra, e);
            throw e;
        }
        return aligned;
    }

    private void mapFixed(final long address, final long length, final int prot, final int fd, final long position)
            throws IOException {
        final long mapped = mmap(address, length, prot, MAP_SHARED | MAP_FIXED, fd, position);
        if (mapped != address) {
            throw new IOException("mmap of " + length + " bytes at file position " + position + " mapped address " +
                    mapped + " instead of " + address);
        }
    }

    private void unmapOnFailure(final long address, final long length, final Throwable failure) {
        try {
            munmap(address, length);
        } catch (final IOException | RuntimeException | Error e) {
            failure.addSuppressed(e);
        }
    }

    private static IOException failure(final String call, final MemorySegment callState) {
        return new IOException(call + " failed with errno " + (int) CALL_STATE_ERRNO.get(callState, 0L));
    }

    /** Returns the mapped address; a failing call is repeated with errno capture, a second failure thrown */
    private long mmap(final long address, final long length, final int prot, final int flags, final int fd,
                      final long offset) throws IOException {
        try {
            final long mapped = (long) mmap.invokeExact(address, length, prot, flags, fd, offset);
            if (mapped != MAP_FAILED) {
                return mapped;
            }
            try (final Arena arena = Arena.ofConfined()) {
                final MemorySegment callState = arena.allocate(CALL_STATE_LAYOUT);
                final long retried = (long) mmapCapturingErrno.invokeExact(callState, address, length, prot, flags,
                        fd, offset);
                if (retried != MAP_FAILED) {
                    return retried;
                }
                throw failure(fd < 0 ? "mmap reserving " + length + " bytes"
                        : "mmap of " + length + " bytes at file position " + offset, callState);
            }
        } catch (final IOException e) {
            throw e;
        } catch (final Throwable t) {
            throw nativeCallFailed("mmap", t);
        }
    }

    private void munmap(final long address, final long length) throws IOException {
        try {
            if ((int) munmap.invokeExact(address, length) == 0) {
                return;
            }
            try (final Arena arena = Arena.ofConfined()) {
                final MemorySegment callState = arena.allocate(CALL_STATE_LAYOUT);
                if ((int) munmapCapturingErrno.invokeExact(callState, address, length) != 0) {
                    throw failure("munmap of " + length + " bytes", callState);
                }
            }
        } catch (final IOException e) {
            throw e;
        } catch (final Throwable t) {
            throw nativeCallFailed("munmap", t);
        }
    }

    private void close(final int fd) {
        try {
            //closing the descriptor of anonymous memory mapped already, nothing to lose if it fails
            final int ignored = (int) close.invokeExact(fd);
        } catch (final Throwable t) {
            throw nativeCallFailed("close", t);
        }
    }

    private int memfdCreate(final MemorySegment callState, final MemorySegment name, final int flags) {
        try {
            return (int) memfdCreate.invokeExact(callState, name, flags);
        } catch (final Throwable t) {
            throw nativeCallFailed("memfd_create", t);
        }
    }

    private int ftruncate(final MemorySegment callState, final int fd, final long length) {
        try {
            return (int) ftruncate.invokeExact(callState, fd, length);
        } catch (final Throwable t) {
            throw nativeCallFailed("ftruncate", t);
        }
    }

    private int machVmAllocate(final MemorySegment address, final long size) {
        try {
            return (int) machVmAllocate.invokeExact(machTaskSelf, address, size, VM_FLAGS_FIXED | VM_FLAGS_OVERWRITE);
        } catch (final Throwable t) {
            throw nativeCallFailed("mach_vm_allocate", t);
        }
    }

    private int machVmRemap(final MemorySegment targetAddress, final long size, final long sourceAddress,
                            final MemorySegment protections) {
        try {
            return (int) machVmRemap.invokeExact(machTaskSelf, targetAddress, size, 0L,
                    VM_FLAGS_FIXED | VM_FLAGS_OVERWRITE, machTaskSelf, sourceAddress, 0, protections,
                    protections.asSlice(JAVA_INT.byteSize()), VM_INHERIT_COPY);
        } catch (final Throwable t) {
            throw nativeCallFailed("mach_vm_remap", t);
        }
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
