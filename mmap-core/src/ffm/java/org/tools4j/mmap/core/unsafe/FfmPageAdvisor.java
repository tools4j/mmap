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
 * Gives advice on mapped pages through an FFM downcall to {@code madvise} of the C library, on 64-bit Linux; loaded by
 * name by {@link Pages} on Java 22 or later only. The downcall without errno capture is tried first, so that a
 * successful call allocates nothing; only a failing one is repeated with errno capture, in a confined arena.
 */
@Unsafe
final class FfmPageAdvisor implements PageAdvisor {
    //errno value of Linux, the same on x86_64 and aarch64
    private static final int EINTR = 4;
    private static final String ERRNO = "errno";
    private static final StructLayout CALL_STATE_LAYOUT = Linker.Option.captureStateLayout();
    private static final VarHandle CALL_STATE_ERRNO = CALL_STATE_LAYOUT.varHandle(PathElement.groupElement(ERRNO));

    private final MethodHandle madvise;
    private final MethodHandle madviseCapturingErrno;

    FfmPageAdvisor() {
        if (ADDRESS.byteSize() != Long.BYTES) {
            throw new UnsupportedOperationException("Advice on pages through FFM needs a 64-bit platform");
        }
        final Linker linker = Linker.nativeLinker();
        final MemorySegment function = linker.defaultLookup().find("madvise").orElseThrow(() ->
                new UnsupportedOperationException("Advice on pages through FFM needs Linux, madvise not found in the " +
                        "C library"));
        //int madvise(void *addr, size_t length, int advice); the address passed as a long, as 64-bit Linux passes a
        //pointer like a long, so that no segment is allocated per call
        final FunctionDescriptor descriptor = FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_INT);
        this.madvise = linker.downcallHandle(function, descriptor);
        this.madviseCapturingErrno = linker.downcallHandle(function, descriptor,
                Linker.Option.captureCallState(ERRNO));
    }

    @Override
    public int advise(final long address, final long length, final int advice) {
        try {
            while ((int) madvise.invokeExact(address, length, advice) != 0) {
                final int errno = adviseCapturingErrno(address, length, advice);
                if (errno != EINTR) {
                    return errno;
                }
            }
            return 0;
        } catch (final RuntimeException | Error e) {
            throw e;
        } catch (final Throwable t) {
            throw new IllegalStateException("madvise failed: " + t, t);
        }
    }

    private int adviseCapturingErrno(final long address, final long length, final int advice) throws Throwable {
        try (final Arena arena = Arena.ofConfined()) {
            final MemorySegment callState = arena.allocate(CALL_STATE_LAYOUT);
            final int result = (int) madviseCapturingErrno.invokeExact(callState, address, length, advice);
            return result == 0 ? 0 : (int) CALL_STATE_ERRNO.get(callState, 0L);
        }
    }
}
