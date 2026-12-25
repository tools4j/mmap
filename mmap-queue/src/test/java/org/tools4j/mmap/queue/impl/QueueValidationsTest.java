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
package org.tools4j.mmap.queue.impl;

import org.junit.jupiter.api.Test;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.QueueConfigurator;
import org.tools4j.mmap.queue.config.SyncMode;

import java.io.File;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Unit test for {@link QueueValidations}.
 */
class QueueValidationsTest {
    private static final long HUGE_PAGE_SIZE = 2 * 1024 * 1024;
    private static final File DIRECTORY = new File("/mnt/huge/orders");

    private static QueueConfigurator hugePageLayout() {
        return QueueConfig.configure()
                .headerRegionSize((int) HUGE_PAGE_SIZE)
                .payloadRegionSize((int) HUGE_PAGE_SIZE)
                .payloadOverlapSize((int) HUGE_PAGE_SIZE)
                .syncMode(SyncMode.OFF);
    }

    @Test
    void hugePageLayoutWithMultiplesOfTheHugePageSizeIsValid() {
        assertDoesNotThrow(() -> QueueValidations.validateHugePageLayout(hugePageLayout(), DIRECTORY,
                HUGE_PAGE_SIZE));
    }

    @Test
    void anyLayoutIsValidUnlessOnHugetlbfs() {
        assertDoesNotThrow(() -> QueueValidations.validateHugePageLayout(QueueConfig.configure()
                .payloadOverlapSize(64 * 1024).syncMode(SyncMode.ON), DIRECTORY, 0));
    }

    @Test
    void payloadOverlapSizeNotAHugePageMultipleIsRejectedOnHugetlbfs() {
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () ->
                QueueValidations.validateHugePageLayout(hugePageLayout().payloadOverlapSize(64 * 1024), DIRECTORY,
                        HUGE_PAGE_SIZE));
        assertEquals("Payload overlap size 65536 of queue '" + DIRECTORY.getAbsolutePath() + "' is not a multiple " +
                "of the huge page size 2097152 of hugetlbfs; set the payload overlap size to 0 or a multiple",
                e.getMessage());
    }

    @Test
    void storedLayoutNotFittingHugetlbfsIsRejectedWithCopyAdvice() {
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () ->
                QueueValidations.validateStoredHugePageLayout(hugePageLayout().payloadOverlapSize(64 * 1024),
                        DIRECTORY, HUGE_PAGE_SIZE));
        assertEquals("Payload overlap size 65536 of queue '" + DIRECTORY.getAbsolutePath() + "' is not a multiple " +
                "of the huge page size 2097152 of hugetlbfs; the queue was created elsewhere: copy it with a layout " +
                "for hugetlbfs through QueueAdmin.copyTo(..)", e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> QueueValidations.validateStoredHugePageLayout(
                hugePageLayout().syncMode(SyncMode.ON), DIRECTORY, HUGE_PAGE_SIZE));
        assertDoesNotThrow(() -> QueueValidations.validateStoredHugePageLayout(
                hugePageLayout().payloadOverlapSize(64 * 1024).syncMode(SyncMode.ON), DIRECTORY, 0));
    }

    @Test
    void sizesNotMultiplesOfTheHugePageSizeAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> QueueValidations.validateHugePageLayout(
                hugePageLayout().headerRegionSize(1024 * 1024), DIRECTORY, HUGE_PAGE_SIZE));
        assertThrows(IllegalArgumentException.class, () -> QueueValidations.validateHugePageLayout(
                hugePageLayout().minHeaderFileSize(1024 * 1024), DIRECTORY, HUGE_PAGE_SIZE));
    }

    @Test
    void syncingIsRejectedOnHugetlbfs() {
        assertThrows(IllegalArgumentException.class, () -> QueueValidations.validateHugePageLayout(
                hugePageLayout().syncMode(SyncMode.ON), DIRECTORY, HUGE_PAGE_SIZE));
    }

    @Test
    void gigabytePagesWithoutPayloadOverlapAreValid() {
        final int gigabyte = 1024 * 1024 * 1024;
        assertDoesNotThrow(() -> QueueValidations.validateHugePageLayout(hugePageLayout().headerRegionSize(gigabyte)
                .payloadRegionSize(gigabyte).payloadOverlapSize(0).minHeaderFileSize(gigabyte)
                .minPayloadFileSize(gigabyte), DIRECTORY, gigabyte));
    }
}
