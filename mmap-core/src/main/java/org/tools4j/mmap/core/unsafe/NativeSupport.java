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

import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * Whether native calls through FFM are possible, shared by the native allocation of file space, the advice on
 * mapped pages and contiguous mappings: FFM needs Java 22 or later, a platform supporting the call (each user checks
 * its own), and native access enabled to avoid the JVM's warning.
 */
public enum NativeSupport {
    ;

    /** The Java version from which on FFM is available */
    public static final int FFM_JAVA_VERSION = 22;
    /** Whether the running JVM has FFM */
    public static final boolean FFM_JDK = Runtime.version().feature() >= FFM_JAVA_VERSION;

    /**
     * Returns whether native access is enabled for mmap-core, with {@code --enable-native-access}; false before
     * Java 22. Checked once, on first use.
     *
     * @return true if native access is enabled
     */
    public static boolean nativeAccessEnabled() {
        return NativeAccess.ENABLED;
    }

    private static final class NativeAccess {
        static final boolean ENABLED = FFM_JDK && check();

        /** Returns Module.isNativeAccessEnabled() of this module, public API since Java 22 */
        private static boolean check() {
            try {
                //noinspection JavaLangInvokeHandleSignature: public API since Java 22, only invoked there
                return (boolean) MethodHandles.publicLookup()
                        .findVirtual(Module.class, "isNativeAccessEnabled", MethodType.methodType(boolean.class))
                        .invokeExact(NativeSupport.class.getModule());
            } catch (final Throwable e) {
                throw new IllegalStateException("Failed to check whether native access is enabled", e);
            }
        }
    }
}
