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
package org.tools4j.mmap.mapping.unsafe;

import org.tools4j.mmap.mapping.impl.RecurringRunner.StoppableRecurring;

import static java.util.Objects.requireNonNull;

/**
 * The work of an {@link AsyncRegionMapper} on the runtime thread: maps the regions its {@link AheadMapper} requests,
 * through its own file mapper for the thread, and touches them and ahead of the requester's position through the
 * {@link AheadToucher}, if touching ahead is on.
 *
 * @param fileMapper  the file mapper for the runtime thread
 * @param aheadMapper the mapper requesting the regions to map ahead
 * @param toucher     touches the regions mapped ahead and ahead of the requester's position, null if touching ahead
 *                    is off
 */
record AheadTask(FileMapper fileMapper, AheadMapper aheadMapper, AheadToucher toucher) implements StoppableRecurring {
    AheadTask {
        requireNonNull(fileMapper);
        requireNonNull(aheadMapper);
    }

    @Override
    public int execute() {
        if (toucher == null) {
            return aheadMapper.mapRequested(fileMapper, AheadMapper.MappedCallback.NO_OP);
        }
        return aheadMapper.mapRequested(fileMapper, toucher.mappedCallback()) + toucher.touch(fileMapper);
    }

    /** Maps nothing ahead any more, its mappings are unmapped by the closing thread */
    @Override
    public boolean finish() {
        return true;
    }
}
