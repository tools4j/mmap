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

import org.tools4j.mmap.core.platform.OS;

import java.io.FileDescriptor;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.channels.FileChannel;

/**
 * The JDK's internal file channel implementation, reached through the {@linkplain UnsafeAccess#trustedLookup() trusted
 * lookup}: a channel's file descriptor, its number or native handle, and the file dispatcher. Through method handles
 * typed with public types only, so that they are invoked exactly, without boxing or allocation.
 */
public enum FileChannelInternals {
    ;

    /** {@code sun.nio.ch.FileChannelImpl} */
    static final Class<?> FILE_CHANNEL_CLASS;
    /** {@code sun.nio.ch.FileDispatcher} */
    static final Class<?> DISPATCHER_CLASS;
    /** True if the dispatcher is static, shared by all channels: since Java 21, an instance field before */
    static final boolean STATIC_DISPATCHER;
    /** (FileChannel) to FileDescriptor */
    static final MethodHandle GET_FILE_DESCRIPTOR;
    /** (FileChannel) to the dispatcher as an Object */
    private static final MethodHandle GET_DISPATCHER;
    /** () to the dispatcher as an Object, null unless static */
    private static final MethodHandle GET_STATIC_DISPATCHER;
    /** (FileDescriptor) to the descriptor's number */
    private static final MethodHandle GET_FD_NUMBER;
    /** (FileDescriptor) to the descriptor's handle, on Windows */
    private static final MethodHandle GET_FD_HANDLE;
    static {
        try {
            final MethodHandles.Lookup lookup = UnsafeAccess.trustedLookup();
            FILE_CHANNEL_CLASS = Class.forName("sun.nio.ch.FileChannelImpl");
            DISPATCHER_CLASS = Class.forName("sun.nio.ch.FileDispatcher");
            GET_FILE_DESCRIPTOR = lookup.unreflectGetter(FILE_CHANNEL_CLASS.getDeclaredField("fd"))
                    .asType(MethodType.methodType(FileDescriptor.class, FileChannel.class));
            final Field dispatcherField = FILE_CHANNEL_CLASS.getDeclaredField("nd");
            final MethodHandle dispatcherGetter = lookup.unreflectGetter(dispatcherField);
            STATIC_DISPATCHER = Modifier.isStatic(dispatcherField.getModifiers());
            GET_STATIC_DISPATCHER = STATIC_DISPATCHER
                    ? dispatcherGetter.asType(MethodType.methodType(Object.class)) : null;
            GET_DISPATCHER = STATIC_DISPATCHER
                    ? MethodHandles.dropArguments(GET_STATIC_DISPATCHER, 0, FileChannel.class)
                    : dispatcherGetter.asType(MethodType.methodType(Object.class, FileChannel.class));
            GET_FD_NUMBER = lookup.findGetter(FileDescriptor.class, "fd", int.class);
            GET_FD_HANDLE = lookup.findGetter(FileDescriptor.class, "handle", long.class);
        } catch (final Throwable e) {
            throw new IllegalStateException("Failed to access the JDK's file channel internals", e);
        }
    }

    /**
     * Returns the file descriptor of the channel. Allocates nothing.
     *
     * @param channel the file channel
     * @return the file descriptor
     */
    public static FileDescriptor fileDescriptor(final FileChannel channel) {
        try {
            return (FileDescriptor) GET_FILE_DESCRIPTOR.invokeExact(channel);
        } catch (final Throwable e) {
            throw new IllegalStateException("Failed to get the file descriptor of " + channel, e);
        }
    }

    /**
     * Returns the number of the file descriptor, on Linux and macOS. Allocates nothing.
     *
     * @param fd the file descriptor
     * @return the number of the file descriptor
     */
    public static int fdNumber(final FileDescriptor fd) {
        try {
            return (int) GET_FD_NUMBER.invokeExact(fd);
        } catch (final Throwable e) {
            throw new IllegalStateException("Failed to get the number of file descriptor " + fd, e);
        }
    }

    /**
     * Returns the native handle of the channel's file: the file descriptor's number on Linux and macOS, the file
     * handle on Windows. Allocates nothing.
     *
     * @param channel the file channel, open
     * @return the native handle
     */
    public static long nativeHandle(final FileChannel channel) {
        final FileDescriptor fd = fileDescriptor(channel);
        if (!OS.WINDOWS) {
            return fdNumber(fd);
        }
        try {
            return (long) GET_FD_HANDLE.invokeExact(fd);
        } catch (final Throwable e) {
            throw new IllegalStateException("Failed to get the handle of file descriptor " + fd, e);
        }
    }

    /**
     * Returns the file dispatcher of the channel, shared by all channels since Java 21. Allocates nothing.
     *
     * @param channel the file channel
     * @return the file dispatcher, a {@code sun.nio.ch.FileDispatcher}
     */
    public static Object dispatcher(final FileChannel channel) {
        try {
            return (Object) GET_DISPATCHER.invokeExact(channel);
        } catch (final Throwable e) {
            throw new IllegalStateException("Failed to get the file dispatcher of " + channel, e);
        }
    }

    /** Returns the dispatcher shared by all channels, Java 21 or later only */
    static Object staticDispatcher() {
        try {
            return (Object) GET_STATIC_DISPATCHER.invokeExact();
        } catch (final Throwable e) {
            throw new IllegalStateException("Failed to get the file dispatcher", e);
        }
    }
}
