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
package org.tools4j.mmap.mapping.impl;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tools4j.mmap.mapping.api.AccessMode;
import org.tools4j.mmap.mapping.unsafe.FileMapper;
import org.tools4j.mmap.mapping.unsafe.MappingMode;

import java.io.File;

import static java.util.Objects.requireNonNull;

class LoggingFileMapper implements FileMapper {

    private static final Logger LOGGER = LoggerFactory.getLogger(LoggingFileMapper.class);
    private final FileMapper mapper;
    LoggingFileMapper(final FileMapper mapper) {
        this.mapper = requireNonNull(mapper);
    }

    @Override
    public AccessMode accessMode() {
        return mapper.accessMode();
    }

    @Override
    public File file() {
        return mapper.file();
    }

    @Override
    public long mappingLimit() {
        return mapper.mappingLimit();
    }

    @Override
    public boolean continuousAcrossFiles() {
        return mapper.continuousAcrossFiles();
    }

    @Override
    public long map(final long position, final long length, final MappingMode mode) {
        final long address = mapper.map(position, length, mode);
        LOGGER.info("map: {} -> @{}", position, address);
        return address;
    }

    @Override
    public void unmap(final long position, final long address, final long length) {
        mapper.unmap(position, address, length);
        LOGGER.info("unmap: {} -> @{}", position, address);
    }

    @Override
    public void sync(final long position, final long address, final int offset, final int length) {
        mapper.sync(position, address, offset, length);
        LOGGER.info("sync: {} -> @{}+{}+{}", position, address, offset, length);
    }

    @Override
    public long syncCount() {
        return mapper.syncCount();
    }

    @Override
    public long nextFilePosition(final long position) {
        final long next = mapper.nextFilePosition(position);
        LOGGER.info("nextFilePosition: {} -> {}", position, next);
        return next;
    }

    @Override
    public boolean isClosed() {
        return mapper.isClosed();
    }

    @Override
    public void close() {
        LOGGER.info("Closing: {}", this);
        mapper.close();
    }

    @Override
    public String toString() {
        return "LoggingFileMapper{mapper=" + mapper + '}';
    }
}
