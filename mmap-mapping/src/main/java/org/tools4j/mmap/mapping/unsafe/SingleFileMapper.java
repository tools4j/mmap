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
package org.tools4j.mmap.mapping.unsafe;

import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;

/** A file mapper of one file, which also provides the channel to map a range of it otherwise, e.g. contiguously. */
interface SingleFileMapper extends FileMapper {
    /**
     * Returns the channel of the file once the given range of it exists, creating or extending the file as the mode
     * allows, like {@link #map(long, long, MappingMode) map} before mapping; the channel stays open until the file
     * mapper is closed.
     *
     * @param position the position of the range in the file
     * @param length   the length of the range
     * @param mode     whether the file may be created or extended
     * @return the channel, or null if the range is not available yet
     * @throws IllegalArgumentException if the range exceeds the mapping limit unless the mode is
     *                                  {@link MappingMode#MAP_IF_EXISTS}
     * @throws IllegalStateException    if this mapper is closed, or if the file cannot be opened or extended
     * @throws UncheckedIOException     if creating, opening, initialising or extending the file fails
     */
    FileChannel channel(long position, long length, MappingMode mode);
}
