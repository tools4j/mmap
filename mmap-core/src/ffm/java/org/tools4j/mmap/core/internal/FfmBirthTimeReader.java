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

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout.PathElement;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * Reads the birth time of a file through the Foreign Function and Memory API, Java 22 or later, calling {@code statx}
 * of the C library on 64-bit Linux (kernel 4.11, glibc 2.28 or later); compiled only when building with Java 22 or
 * later and loaded by name. Creating the downcall handle is a restricted operation, warning unless
 * {@code --enable-native-access} allows it, and throwing {@link IllegalCallerException} once the JVM denies it.
 * <p>
 * Allocates a confined arena per call, for the status buffer and the captured {@code errno}, which is acceptable for a
 * check when a file is opened.
 */
final class FfmBirthTimeReader implements BirthTimeReader {
    /** Size of struct statx, the same on all 64-bit architectures */
    private static final long STATX_SIZE = 256;
    private static final long STX_MASK_OFFSET = 0;
    /** Offset of stx_btime, a struct statx_timestamp of a 64-bit tv_sec and a 32-bit tv_nsec */
    private static final long STX_BTIME_OFFSET = 80;
    private static final int STATX_BTIME = 0x800;
    /** Status of the file descriptor itself, the path being empty */
    private static final int AT_EMPTY_PATH = 0x1000;
    //errno values of Linux, the same on x86_64 and aarch64
    private static final int EINTR = 4;
    private static final int EINVAL = 22;
    private static final int ENOSYS = 38;
    private static final String ERRNO = "errno";
    private static final StructLayout CALL_STATE_LAYOUT = Linker.Option.captureStateLayout();
    private static final VarHandle CALL_STATE_ERRNO = CALL_STATE_LAYOUT.varHandle(PathElement.groupElement(ERRNO));

    private final MethodHandle statx;

    FfmBirthTimeReader() {
        if (ADDRESS.byteSize() != Long.BYTES) {
            throw new UnsupportedOperationException("Reading birth times through FFM needs a 64-bit platform");
        }
        final Linker linker = Linker.nativeLinker();
        final MemorySegment function = linker.defaultLookup().find("statx").orElseThrow(() ->
                new UnsupportedOperationException("Reading birth times through FFM needs Linux, statx not found in " +
                        "the C library"));
        //int statx(int dirfd, const char *pathname, int flags, unsigned int mask, struct statx *statxbuf)
        this.statx = linker.downcallHandle(function,
                FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS),
                Linker.Option.captureCallState(ERRNO));
    }

    @Override
    public long birthTime(final int fd) throws IOException {
        try (final Arena arena = Arena.ofConfined()) {
            final MemorySegment callState = arena.allocate(CALL_STATE_LAYOUT);
            final MemorySegment emptyPath = arena.allocateFrom("");
            final MemorySegment status = arena.allocate(STATX_SIZE, Long.BYTES);
            int errno;
            do {
                final int result = (int) statx.invokeExact(callState, fd, emptyPath, AT_EMPTY_PATH, STATX_BTIME,
                        status);
                errno = result == 0 ? 0 : (int) CALL_STATE_ERRNO.get(callState, 0L);
            } while (errno == EINTR);
            if (errno == ENOSYS || errno == EINVAL) {
                return FileIdentity.UNKNOWN_BIRTH_TIME;//kernel before 4.11, or flags not supported
            }
            if (errno != 0) {
                throw new IOException("statx failed with errno " + errno + " for file descriptor " + fd);
            }
            if ((status.get(JAVA_INT, STX_MASK_OFFSET) & STATX_BTIME) == 0) {
                return FileIdentity.UNKNOWN_BIRTH_TIME;
            }
            final long seconds = status.get(JAVA_LONG, STX_BTIME_OFFSET);
            final long nanos = Integer.toUnsignedLong(status.get(JAVA_INT, STX_BTIME_OFFSET + Long.BYTES));
            final long birthTime = seconds * 1_000_000_000L + nanos;
            return birthTime == FileIdentity.UNKNOWN_BIRTH_TIME ? 1 : birthTime;
        } catch (final IOException | RuntimeException | Error e) {
            throw e;
        } catch (final Throwable t) {
            throw new IllegalStateException("statx failed: " + t, t);
        }
    }
}
