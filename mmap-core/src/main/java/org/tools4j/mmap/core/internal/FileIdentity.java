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
import java.nio.channels.FileChannel;

/**
 * The identity of a file, persisted to recognise the file later: its {@linkplain FileChannels#fileId(FileChannel)
 * ID} within its file system, and its {@linkplain FileChannels#birthTime(FileChannel) birth time} where known. A copy
 * of the file has another identity, also one created where the original was deleted, since Linux file systems reuse the
 * inode numbers of deleted files at once, while the birth time cannot be set.
 *
 * @param id        the ID of the file
 * @param birthTime the birth time in nanoseconds since the epoch, or {@link #UNKNOWN_BIRTH_TIME}
 */
public record FileIdentity(long id, long birthTime) {
    /** The birth time of a file system not recording it, or of a JVM unable to read it */
    public static final long UNKNOWN_BIRTH_TIME = 0;

    /**
     * Returns the identity of the file of the channel; allocates, for a check when a file is opened, not on a hot path.
     *
     * @param channel the file channel
     * @return the identity of the file
     * @throws IOException if the file cannot be identified
     */
    public static FileIdentity of(final FileChannel channel) throws IOException {
        return new FileIdentity(FileChannels.fileId(channel), FileChannels.birthTime(channel));
    }

    /**
     * Returns whether this is the identity of the same file as the other: the IDs are equal, and so are the birth
     * times, unless either is unknown, for instance if one was taken by a JVM unable to read it.
     *
     * @param other the other identity
     * @return true if the same file
     */
    public boolean matches(final FileIdentity other) {
        return id == other.id &&
                (birthTime == UNKNOWN_BIRTH_TIME || other.birthTime == UNKNOWN_BIRTH_TIME ||
                        birthTime == other.birthTime);
    }
}
