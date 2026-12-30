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
package org.tools4j.mmap.mapping.config;

import org.tools4j.mmap.core.internal.FileStores;

import java.io.File;
import java.io.UncheckedIOException;

/**
 * How mapping ahead touches pages, faulting them in before the thread using a mapping gets there, part of the
 * {@link AsyncMappingConfig}: ahead of the mapping's position at a distance adapting to its progress, or whole regions
 * as they are mapped ahead. Pages are touched as the {@link PreTouchMethod} defines, through {@code madvise} or by
 * touching them. A sync write-protects pages, so pages ahead are touched again after a sync of the file.
 * <p>
 * {@link #AUTO} is {@linkplain #resolve(File, PreTouchMethod) resolved} per file when a region mapper is created.
 */
public enum TouchAheadMode {
    /**
     * {@link #REGION} on a file system in memory, of type {@code tmpfs}, {@code ramfs} or {@code hugetlbfs}, where no
     * writeback is held up by pages touched far ahead, if the pre-touch method {@linkplain PreTouchMethod#populates()
     * populates} pages, and {@link #ADAPTIVE} otherwise: on disk, and in memory where pages are touched one by one;
     * the default.
     */
    AUTO,
    /**
     * Touches ahead of the mapping's position, at its average rate plus four times the rate's mean deviation times a
     * lead time, between a minimum and a maximum distance, at most a chunk at a time; tuned by the system properties
     * {@value MappingConfigurations#TOUCH_AHEAD_LEAD_PROPERTY},
     * {@value MappingConfigurations#TOUCH_AHEAD_MIN_PROPERTY},
     * {@value MappingConfigurations#TOUCH_AHEAD_MAX_PROPERTY} and
     * {@value MappingConfigurations#TOUCH_AHEAD_CHUNK_PROPERTY}.
     */
    ADAPTIVE,
    /**
     * Touches whole regions, as they are mapped ahead, and for a writable file on disk the rest of the region from the
     * mapping's position after each sync of the file, at most a chunk of
     * {@value MappingConfigurations#TOUCH_AHEAD_CHUNK_PROPERTY} at a time.
     */
    REGION,
    /** Touches nothing. */
    OFF;

    /**
     * Returns this mode resolved for the given file and pre-touch method: {@link #AUTO} as {@link #REGION} if the
     * pre-touch method {@linkplain PreTouchMethod#populates() populates} pages and the file is on a file system in
     * memory, of type {@code tmpfs}, {@code ramfs} or {@code hugetlbfs}, and as {@link #ADAPTIVE} otherwise, the
     * other modes as they are. Resolving {@link #AUTO} with a populating pre-touch method reads the type of the file
     * system of the file, or of its nearest existing ancestor if it does not exist yet.
     *
     * @param file           the file, or the base file of rolling files, which may not exist yet
     * @param preTouchMethod the pre-touch method, e.g. {@link MappingConfigurations#defaultPreTouchMethod()}
     * @return {@link #ADAPTIVE}, {@link #REGION} or {@link #OFF}
     * @throws UncheckedIOException if the file system of the file must be and cannot be determined
     */
    public TouchAheadMode resolve(final File file, final PreTouchMethod preTouchMethod) {
        if (this != AUTO) {
            return this;
        }
        return preTouchMethod.populates() && FileStores.isInMemory(FileStores.type(file)) ? REGION : ADAPTIVE;
    }
}
