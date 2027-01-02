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
import org.tools4j.mmap.mapping.api.Mappings;
import org.tools4j.mmap.queue.api.Appender;
import org.tools4j.mmap.queue.api.AppendingContext;
import org.tools4j.mmap.queue.api.EntryHandler;
import org.tools4j.mmap.queue.api.Move;
import org.tools4j.mmap.queue.api.Poller;
import org.tools4j.mmap.queue.api.Queue;
import org.tools4j.mmap.queue.config.MappingStrategy;
import org.tools4j.mmap.queue.config.QueueConfig;
import org.tools4j.mmap.queue.config.SyncMode;
import org.tools4j.mmap.mapping.api.OpenMode;

import java.io.File;
import java.util.Arrays;

/**
 * Times each append and poll with sync mapping, 2 MB regions and 8 MB payload files, by where it is in the payload
 * file; temporary, for the cost of mirror windows at file ends, run by file-end-harness.sh.
 */
public class FileEndHarness {
    static final int LENGTH = 100;
    static final int ENTRY = 112;                        // 8-byte header + 100, 8-aligned
    static final long REGION = 2 << 20;
    static final long FILE = 8 << 20;
    static final int HEADER_ENTRIES_PER_REGION = (int) (REGION / 8);
    static final boolean MIRROR = !"OFF".equals(System.getProperty("mmap.mapping.mirrorMapping"));
    static long[] positions;
    static final String[] CATEGORIES = {"last region", "file start", "other region", "header region", "none"};

    public static void main(final String[] args) throws Exception {
        final File base = new File(args[0]);
        final int warmup = Integer.parseInt(args[1]);
        final int entries = Integer.parseInt(args[2]);
        System.out.println("mirrorMapping=" + System.getProperty("mmap.mapping.mirrorMapping", "AUTO")
                + " entries=" + entries);
        run(new File(base, "warmup"), warmup, false);
        run(new File(base, "measured"), entries, true);
    }

    static void run(final File dir, final int entries, final boolean print) {
        final QueueConfig config = QueueConfig.configure()
                .mappingStrategy(MappingStrategy.SyncMappingStrategyWithAsyncUnmapping)
                .headerRegionSize((int) REGION).payloadRegionSize((int) REGION)
                .minPayloadFileSize(FILE).maxPayloadFileSize(FILE)
                .syncMode(SyncMode.OFF)
                .toImmutableQueueConfig();
        final long[] appendNanos = new long[entries];
        final long[] pollNanos = new long[entries];
        final long mappingsBefore = Mappings.mappingCount();
        try (final Queue queue = Queue.open(dir, OpenMode.CREATE, config)) {
            final Appender appender = queue.createAppender();
            for (int i = 0; i < entries; i++) {
                final long start = System.nanoTime();
                try (final AppendingContext context = appender.appending(LENGTH)) {
                    context.buffer().putInt(0, i);
                    context.commit(LENGTH);
                }
                appendNanos[i] = System.nanoTime() - start;
            }
            final long mappingsAfterAppend = Mappings.mappingCount();
            final Poller poller = queue.createPoller();
            final EntryHandler handler = (header, buffer, offset, length) -> Move.NEXT;
            for (int i = 0; i < entries; i++) {
                final long start = System.nanoTime();
                final int result = poller.poll(handler);
                pollNanos[i] = System.nanoTime() - start;
                if (result != Poller.ENTRY_POLLED) {
                    throw new IllegalStateException("poll " + i + " returned " + result);
                }
            }
            if (print) {
                positions = positions(entries);
                System.out.println("mappings created during append: " + (mappingsAfterAppend - mappingsBefore));
                report("append", appendNanos);
                report("poll", pollNanos);
            }
        }
    }

    static long[] positions(final int entries) {
        final long[] result = new long[entries];
        long position = 0;
        for (int i = 0; i < entries; i++) {
            if (!MIRROR && position % FILE + ENTRY > FILE) {
                position += FILE - position % FILE;
            }
            result[i] = position;
            position += ENTRY;
        }
        return result;
    }

    static int category(final int index) {
        if (index > 0 && index % HEADER_ENTRIES_PER_REGION == 0) {
            return 3;
        }
        final long position = positions[index];
        if (index == 0 || position / REGION == positions[index - 1] / REGION) {
            return 4;
        }
        final long offsetInFile = position % FILE;
        return offsetInFile < REGION ? 1 : offsetInFile >= FILE - REGION ? 0 : 2;
    }

    static void report(final String name, final long[] nanos) {
        System.out.println("== " + name);
        System.out.printf("  %-14s %7s %9s %9s %9s %9s %7s%n", "category", "count", "p50 us", "p99 us", "max us",
                "sum ms", ">20us");
        for (int c = 0; c < CATEGORIES.length; c++) {
            int n = 0;
            for (int i = 0; i < nanos.length; i++) {
                if (category(i) == c) n++;
            }
            final long[] values = new long[n];
            int k = 0, slow = 0;
            long sum = 0;
            for (int i = 0; i < nanos.length; i++) {
                if (category(i) == c) {
                    values[k++] = nanos[i];
                    sum += nanos[i];
                    if (nanos[i] > 20_000) slow++;
                }
            }
            Arrays.sort(values);
            System.out.printf("  %-14s %7d %9.1f %9.1f %9.1f %9.1f %7d%n", CATEGORIES[c], n,
                    values[n / 2] / 1e3, values[(int) Math.min(n - 1, n * 0.99)] / 1e3, values[n - 1] / 1e3,
                    sum / 1e6, slow);
        }
        final long[] all = nanos.clone();
        Arrays.sort(all);
        System.out.printf("  all: p50 %.2f p99 %.2f p99.9 %.2f p99.99 %.1f max %.1f us%n", all[all.length / 2] / 1e3,
                all[(int) (all.length * 0.99)] / 1e3, all[(int) (all.length * 0.999)] / 1e3,
                all[(int) (all.length * 0.9999)] / 1e3, all[all.length - 1] / 1e3);
    }
}
