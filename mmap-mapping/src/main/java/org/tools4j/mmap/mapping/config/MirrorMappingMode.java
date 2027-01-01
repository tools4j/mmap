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
package org.tools4j.mmap.mapping.config;

/**
 * Whether the mapping of the last region of a rolling file continues with the next file, so that a slice can extend
 * from one file into the next, as within a file: the window of the region and the next one is then mapped from both
 * files contiguously, a mirror mapping. Needs {@linkplain MappingConfig#overlap() overlap}, Java 22 or later, 64-bit
 * Linux, macOS or Windows, and native access, enabled with {@code --enable-native-access=ALL-UNNAMED}; without, the
 * mapping of the last region ends at the end of its file. Selected by the system property
 * {@value MappingConfigurations#MIRROR_MAPPING_PROPERTY}, see {@link MappingConfigurations#defaultMirrorMappingMode()}.
 * <p>
 * Writers create the next file when they map the last region of a file; readers can map the last region of a file
 * only once the next file exists. A slice extending into the next file can only be read through a mirror mapping.
 */
public enum MirrorMappingMode {
    /**
     * Mirror maps rolling files where supported, the default; warns once per JVM and cause where it is not, as slices
     * then cannot extend into the next file.
     */
    AUTO,
    /** Never mirror maps: the mapping of the last region of a rolling file ends at the end of its file. */
    OFF
}
