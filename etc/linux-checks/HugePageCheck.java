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

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * Checks the kernel behaviour that huge page support and pre-touching through {@code madvise} rely on (roadmap items
 * 6 and 7c), on Linux, Java 22 or later, without building the project:
 * <pre>
 * java --enable-native-access=ALL-UNNAMED etc/linux-checks/HugePageCheck.java run [&lt;dir&gt;...]
 * </pre>
 * Without directories it checks a disk directory ({@code build/linux-checks}), {@code /dev/shm}, every
 * {@code hugetlbfs} mount and {@code tmpfs} mount with a {@code huge=} option it finds, and the mounts under
 * {@code /mnt/mmap-*} that {@code huge-pages.sh setup} creates. Checks that may crash the JVM with {@code SIGBUS} run
 * in a child JVM. The report is Markdown, also appended to {@code $GITHUB_STEP_SUMMARY} if set. The exit code is 0
 * unless the program itself fails: the checks report facts, they don't pass or fail.
 */
public enum HugePageCheck {
    ;

    private static final long KB = 1024;
    private static final long MB = 1024 * KB;
    private static final long CHECK_SIZE = 64 * MB;
    private static final long OVERLAP = 64 * KB;
    private static final long ADVICE_SIZE = 32 * MB;
    private static final int MSYNC_WRITES = 64;
    private static final int MSYNC_WRITE_LENGTH = 100;
    private static final long PROTECTION_SIZE = 4 * MB;
    private static final String SETUP_MOUNTS = "/mnt/mmap-";
    private static final String CHILD = "child";
    private static final String LOCK_FILE = "check.lck";

    public static void main(final String... args) throws Throwable {
        if (args.length == 0 || args[0].equals("-h") || args[0].equals("--help")) {
            usage();
            return;
        }
        switch (args[0]) {
            case "run" -> run(List.of(args).subList(1, args.length));
            case CHILD -> child(args[1], Path.of(args[2]), Long.parseLong(args[3]));
            default -> {
                System.err.println("Unknown command: " + args[0]);
                usage();
                System.exit(2);
            }
        }
    }

    private static void usage() {
        System.out.println("""
                Checks the kernel behaviour behind huge page support and pre-touching through madvise.

                Usage: java --enable-native-access=ALL-UNNAMED etc/linux-checks/HugePageCheck.java run [<dir>...]

                  <dir>  directories to check, each on its own file system; by default build/linux-checks (disk),
                         /dev/shm, every hugetlbfs mount and tmpfs mount with a huge= option found, and the
                         mounts under /mnt/mmap-*

                Mount hugetlbfs, tmpfs with transparent huge pages and xfs first with
                  sudo etc/linux-checks/huge-pages.sh setup [<huge pages>]
                Linux and Java 22 or later only. Checks that may crash the JVM run in a child JVM.""");
    }

    //--- run ---

    private static void run(final List<String> dirArgs) throws Throwable {
        if (!System.getProperty("os.name").equals("Linux")) {
            throw new IllegalStateException("Linux only, not " + System.getProperty("os.name"));
        }
        final List<Path> dirs = new ArrayList<>();
        if (dirArgs.isEmpty()) {
            dirs.add(Path.of("build", "linux-checks").toAbsolutePath());
            dirs.add(Path.of("/dev/shm"));
            for (final Mount mount : Mount.all()) {
                final boolean huge = mount.type().equals("hugetlbfs") ||
                        mount.type().equals("tmpfs") && mount.hasHugeOption() ||
                        mount.point().startsWith(SETUP_MOUNTS);
                if (huge && Files.isWritable(Path.of(mount.point()))) {//not e.g. /dev/hugepages, owned by root
                    dirs.add(Path.of(mount.point()));
                }
            }
        } else {
            dirArgs.forEach(dir -> dirs.add(Path.of(dir).toAbsolutePath()));
        }
        final Report report = new Report();
        system(report);
        for (final Path dir : dirs) {
            Path checkDir = null;
            report.section(dir.toString());
            try {
                Files.createDirectories(dir);
                checkDir = Files.createTempDirectory(dir, "huge-page-check");
                directory(report, dir, checkDir);
            } catch (final Throwable t) {
                report.row("failed", t.toString());
            } finally {
                if (checkDir != null) {
                    deleteAll(checkDir);
                }
            }
        }
        report.print();
    }

    private static void system(final Report report) throws IOException {
        report.section("System");
        report.row("kernel", read("/proc/sys/kernel/osrelease"));
        report.row("architecture", System.getProperty("os.arch"));
        report.row("Java", Runtime.version().toString());
        report.row("page size", Native.pageSize() + " bytes");
        final Map<String, String> meminfo = meminfo();
        for (final String key : List.of("Hugepagesize", "HugePages_Total", "HugePages_Free", "HugePages_Rsvd",
                "ShmemHugePages", "ShmemPmdMapped", "FileHugePages")) {
            report.row(key, meminfo.getOrDefault(key, "n/a"));
        }
        report.row("THP enabled", readOrNa("/sys/kernel/mm/transparent_hugepage/enabled"));
        report.row("THP shmem_enabled", readOrNa("/sys/kernel/mm/transparent_hugepage/shmem_enabled"));
        report.row("THP defrag", readOrNa("/sys/kernel/mm/transparent_hugepage/defrag"));
        report.row("THP size (hpage_pmd_size)", thpSize() + " bytes");
    }

    private static void directory(final Report report, final Path dir, final Path checkDir) throws Throwable {
        final Mount mount = Mount.of(dir);
        final boolean hugetlbfs = mount.type().equals("hugetlbfs");
        final long blockSize = Files.getFileStore(dir).getBlockSize();
        report.row("file system", mount.type() + (mount.options().isEmpty() ? "" : ", " + mount.options()));
        report.row("FileStore.type()", Files.getFileStore(dir).type());
        report.row("FileStore.getBlockSize()", blockSize + " bytes");
        final long hugePageSize = hugetlbfs ? hugetlbPageSize(mount, blockSize) : 0;
        lockFiles(report, checkDir);
        final boolean tmpfs = mount.type().equals("tmpfs");
        if (tmpfs && Files.getFileStore(dir).getUsableSpace() < 2 * CHECK_SIZE) {
            report.row("usable space", mb(Files.getFileStore(dir).getUsableSpace()) + ", only the full tmpfs checks");
            report.row("populate " + mb(ADVICE_SIZE) + " beyond the size limit, 4 KB pages",
                    childCheck("populateFull", checkDir, 0));
            report.row("populate " + mb(ADVICE_SIZE) + " beyond the size limit, MADV_HUGEPAGE",
                    childCheck("populateFullAdvised", checkDir, 0));
            return;
        }
        if (hugetlbfs) {
            report.row("huge page size (mount option or meminfo)", hugePageSize + " bytes");
            hugetlbfs(report, checkDir, hugePageSize);
        }
        final long pageSize = hugetlbfs ? hugePageSize : Native.pageSize();
        final long size = checkSize(hugetlbfs, hugePageSize);
        if (size == 0) {
            report.row("populate and touch", "skipped: not enough free huge pages");
            return;
        }
        populate(report, checkDir, size, pageSize, hugetlbfs);
        if (!hugetlbfs) {
            report.row("fallocate " + mb(size), Native.fallocateResult(checkDir.resolve("fallocate"), size));
            hugePageAdvice(report, checkDir);
            if (tmpfs) {
                provisionByPopulate(report, checkDir);
            } else {
                msyncSmallWrites(report, checkDir);
                msyncWriteProtection(report, checkDir);
            }
        }
    }

    private static long hugetlbPageSize(final Mount mount, final long blockSize) throws IOException {
        final String option = mount.option("pagesize");
        if (option != null) {
            return parseSize(option);
        }
        final String meminfo = meminfo().get("Hugepagesize");
        return meminfo != null ? parseSize(meminfo.replace(" kB", "K")) : blockSize;
    }

    /** The check size: 64 MB, on hugetlbfs at most a quarter of the free huge pages, 0 if none are free */
    private static long checkSize(final boolean hugetlbfs, final long hugePageSize) throws IOException {
        if (!hugetlbfs) {
            return CHECK_SIZE;
        }
        final long free = freeHugePages();
        return Math.min(CHECK_SIZE / hugePageSize, free / 4) * hugePageSize;
    }

    //--- hugetlbfs ---

    private static void hugetlbfs(final Report report, final Path dir, final long hugePageSize) throws Throwable {
        final long hps = hugePageSize;
        report.row("ftruncate to 1 huge page + 64 KB", Native.truncateResult(dir.resolve("truncate"), hps + OVERLAP));
        report.row("write(2) of 4 KB", Native.writeResult(dir.resolve("write"), 4 * KB));
        report.row("fallocate 2 huge pages: free pages before → after", fallocateHuge(dir.resolve("fallocate"), hps));
        report.row("mmap 1 huge page + 64 KB at 0 of a 2-page file, touch last byte",
                childCheck("mapOverlapInFile", dir, hps));
        report.row("mmap 1 huge page + 64 KB at 0 of a 1-page file, touch beyond the file end",
                childCheck("mapOverlapBeyondFile", dir, hps));
        report.row("mmap 1 huge page at offset 64 KB", childCheck("mapUnalignedOffset", dir, hps));
        report.row("munmap 1 huge page + 64 KB of a mapping of 2 pages", childCheck("unmapUnalignedLength", dir, hps));
        report.row("mmap all free huge pages + 1, without fallocate", childCheck("mapExhaustedPool", dir, hps));
        report.row("fallocate all free huge pages + 1", childCheck("fallocateExhaustedPool", dir, hps));
        report.row("touch a page of a 1-page file truncated after mapping", childCheck("touchTruncated", dir, hps));
    }

    private static String fallocateHuge(final Path file, final long hugePageSize) throws Throwable {
        final long before = freeHugePages();
        final String result = Native.fallocateKeeping(file, 2 * hugePageSize);
        final long after = freeHugePages();
        Files.deleteIfExists(file);
        return result + ": " + before + " → " + after + ", " + freeHugePages() + " after deleting the file";
    }

    //--- lock files ---

    /** Checks empty lock files with fcntl locks, as the queue's lock files, a child process trying to lock them */
    private static void lockFiles(final Report report, final Path dir) throws Throwable {
        final Path file = Files.createFile(dir.resolve(LOCK_FILE));
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            report.row("lock file: create empty, open read-write", "ok, size " + Files.size(file));
            try (FileLock ignored = channel.lock()) {
                report.row("lock file: exclusive lock", "acquired");
                report.row("lock file: exclusive held, other process tries exclusive",
                        childCheck("tryLockExclusive", dir, 0));
                report.row("lock file: exclusive held, other process tries shared",
                        childCheck("tryLockShared", dir, 0));
            }
            try (FileLock ignored = channel.lock(0, Long.MAX_VALUE, true)) {
                report.row("lock file: shared lock", "acquired");
                report.row("lock file: shared held, other process tries shared", childCheck("tryLockShared", dir, 0));
                report.row("lock file: shared held, other process tries exclusive",
                        childCheck("tryLockExclusive", dir, 0));
            }
            report.row("lock file: released, other process tries exclusive", childCheck("tryLockExclusive", dir, 0));
        }
        Files.delete(file);
        report.row("lock file: delete", "ok");
    }

    private static String tryLock(final Path file, final boolean shared) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE);
             FileLock lock = channel.tryLock(0, Long.MAX_VALUE, shared)) {
            return lock == null ? "refused" : "acquired";
        }
    }

    //--- populate and touch ---

    private static void populate(final Report report, final Path dir, final long size, final long pageSize,
                                 final boolean hugetlbfs) throws Throwable {
        final String sizeText = mb(size) + ", stride " + pageSize / KB + " KB";
        try (Arena arena = Arena.ofConfined()) {
            final Path touched = dir.resolve("touched");
            final MemorySegment touchMapping = Native.createAndMap(arena, touched, size, hugetlbfs);
            final Measurement touch = Measurement.of(() -> touchPages(touchMapping, size, pageSize));
            report.row("touch " + sizeText, touch.toString());
            Native.unmap(touchMapping, size);
            Files.delete(touched);//frees its huge pages for the next check

            final Path populated = dir.resolve("populated");
            final MemorySegment mapping = Native.createAndMap(arena, populated, size, hugetlbfs);
            final int[] errno = new int[1];
            final Measurement populate = Measurement.of(() ->
                    errno[0] = Native.madvise(mapping, size, Native.MADV_POPULATE_WRITE));
            report.row("madvise(MADV_POPULATE_WRITE) " + mb(size), Native.result(errno[0]) +
                    (errno[0] == 0 ? ", " + populate : ""));
            if (errno[0] == 0) {
                final Measurement after = Measurement.of(() -> touchPages(mapping, size, pageSize));
                report.row("touch " + sizeText + " after populating", after.toString());
            }
            Native.unmap(mapping, size);

            final MemorySegment readOnly = Native.mapReadOnly(arena, populated, size);
            final Measurement populateRead = Measurement.of(() ->
                    errno[0] = Native.madvise(readOnly, size, Native.MADV_POPULATE_READ));
            report.row("madvise(MADV_POPULATE_READ) " + mb(size) + " of a written file, read-only mapping",
                    Native.result(errno[0]) + (errno[0] == 0 ? ", " + populateRead : ""));
            Native.unmap(readOnly, size);
        }
    }

    private static void touchPages(final MemorySegment mapping, final long size, final long pageSize) {
        for (long offset = 0; offset < size; offset += pageSize) {
            mapping.set(JAVA_BYTE, offset, (byte) (mapping.get(JAVA_BYTE, offset) + 1));
        }
    }

    //--- huge page advice ---

    /**
     * Which pages the huge page advices give a mapping at an address aligned to the THP size: of a new file, created
     * through ftruncate or fallocate, and of a written file evicted from the page cache, mapped read-only
     */
    private static void hugePageAdvice(final Report report, final Path dir) throws Throwable {
        final long thp = thpSize();
        final Path file = dir.resolve("advice");
        try (Arena arena = Arena.ofConfined()) {
            final MemorySegment mapping = Native.createAndMap(arena, file, ADVICE_SIZE, false);
            report.row("advice: address of a " + mb(ADVICE_SIZE) + " mapping chosen by the kernel",
                    (mapping.address() % thp == 0 ? "" : "not ") + "aligned to the THP size");
            Native.unmap(mapping, ADVICE_SIZE);
        } finally {
            Files.deleteIfExists(file);
        }
        for (final boolean allocate : new boolean[] {false, true}) {
            for (final Advice advice : Advice.values()) {
                report.row("advice: " + (allocate ? "fallocate" : "ftruncate") + ", " +
                        advice.steps("MADV_POPULATE_WRITE"), adviseWritable(file, thp, allocate, advice));
            }
        }
        for (final Advice advice : List.of(Advice.NONE, Advice.HUGEPAGE, Advice.COLLAPSE)) {
            report.row("advice: written, fsynced, evicted, read-only, " + advice.steps("MADV_POPULATE_READ"),
                    adviseReadOnly(file, thp, advice));
        }
    }

    private static String adviseWritable(final Path file, final long thp, final boolean allocate,
                                         final Advice advice) throws Throwable {
        try (Arena arena = Arena.ofConfined()) {
            final int fd = Native.createFile(file, ADVICE_SIZE, allocate);
            final MemorySegment mapping;
            try {
                mapping = Native.mapAligned(arena, fd, ADVICE_SIZE, thp, true);
            } finally {
                Native.close(fd);
            }
            final String result = advise(mapping, advice, Native.MADV_POPULATE_WRITE);
            Native.unmap(mapping, ADVICE_SIZE);
            return result;
        } finally {
            Files.deleteIfExists(file);
        }
    }

    private static String adviseReadOnly(final Path file, final long thp, final Advice advice) throws Throwable {
        try (Arena arena = Arena.ofConfined()) {
            final int fd = Native.createFile(file, ADVICE_SIZE, false);
            final String evicted;
            final MemorySegment mapping;
            try {
                final MemorySegment written = Native.map(arena, fd, 0, ADVICE_SIZE, true);
                touchPages(written, ADVICE_SIZE, Native.pageSize());
                Native.unmap(written, ADVICE_SIZE);
                evicted = Native.evict(fd, ADVICE_SIZE);
                mapping = Native.mapAligned(arena, fd, ADVICE_SIZE, thp, false);
            } finally {
                Native.close(fd);
            }
            final String result = evicted + "; " + advise(mapping, advice, Native.MADV_POPULATE_READ);
            Native.unmap(mapping, ADVICE_SIZE);
            return result;
        } finally {
            Files.deleteIfExists(file);
        }
    }

    /** Gives the advice, populates the mapping, and returns each step's result and the huge pages mapped */
    private static String advise(final MemorySegment mapping, final Advice advice, final int populate)
            throws Throwable {
        final List<String> steps = new ArrayList<>();
        if (advice.before()) {
            steps.add(timedAdvice(advice.label, mapping, advice.value));
        }
        steps.add(timedAdvice("populate", mapping, populate));
        if (advice == Advice.COLLAPSE) {
            steps.add(timedAdvice(advice.label, mapping, advice.value));
        }
        steps.add(Smaps.hugeFields(mapping.address()));
        return String.join("; ", steps);
    }

    private static String timedAdvice(final String step, final MemorySegment mapping, final int advice)
            throws Throwable {
        final int[] errno = new int[1];
        final Measurement measurement = Measurement.of(() ->
                errno[0] = Native.madvise(mapping, mapping.byteSize(), advice));
        return step + " " + Native.result(errno[0]) + (errno[0] == 0 ? ", " + measurement : "");
    }

    //--- provisioning by populate on tmpfs ---

    /**
     * Whether a file's pages allocated through a temporary mapping, advised and populated, stay huge pages for later
     * mappings, also after fallocate over them, as fallocate allocates 4 KB pages on {@code huge=advise}
     */
    private static void provisionByPopulate(final Report report, final Path dir) throws Throwable {
        final long thp = thpSize();
        final String provision = "provision: ftruncate, temporary mapping populated after MADV_HUGEPAGE and unmapped, ";
        report.row(provision + "new mapping, " + Advice.NONE.steps("MADV_POPULATE_WRITE"),
                provisioned(dir.resolve("provision"), thp, false, Advice.NONE));
        report.row(provision + "new mapping, " + Advice.HUGEPAGE.steps("MADV_POPULATE_WRITE"),
                provisioned(dir.resolve("provision"), thp, false, Advice.HUGEPAGE));
        report.row(provision + "fallocate, new mapping, " + Advice.NONE.steps("MADV_POPULATE_WRITE"),
                provisioned(dir.resolve("provision"), thp, true, Advice.NONE));
        report.row("provision as the library: file of 2 huge pages + 64 KB, then extended to 4 + 64 KB, each time " +
                "a temporary mapping at a kernel-chosen address from the last huge page boundary, rounded up to huge " +
                "pages beyond the file end, MADV_HUGEPAGE, populated to the file end", provisionedUnaligned(
                dir.resolve("provision"), thp));
        report.row("provision through fallocate for comparison: the same file sizes", fallocatedGrowth(
                dir.resolve("provision"), thp));
    }

    /** Provisions through populate: the huge page at the file end allocated whole, for the file to grow into */
    private static String provisionedUnaligned(final Path file, final long thp) throws Throwable {
        try (Arena arena = Arena.ofConfined()) {
            final int fd = Native.open(file, Native.O_RDWR | Native.O_CREAT);
            try {
                final List<String> steps = new ArrayList<>();
                final long hugeBefore = shmemHugePages();
                long size = 0;
                for (final long newSize : new long[] {2 * thp + 64 * KB, 4 * thp + 64 * KB}) {
                    final long start = size - size % thp;
                    final long length = (newSize - start + thp - 1) / thp * thp;
                    final long t0 = System.nanoTime();
                    final MemorySegment temporary = Native.map(arena, fd, start, length, true);
                    final long t1 = System.nanoTime();
                    final String hugepage = Native.result(Native.madvise(temporary, length, Native.MADV_HUGEPAGE));
                    final long t2 = System.nanoTime();
                    Native.truncate(fd, newSize);
                    final long t3 = System.nanoTime();
                    final String populate = Native.result(Native.madvise(temporary, newSize - start,
                            Native.MADV_POPULATE_WRITE));
                    final long t4 = System.nanoTime();
                    Native.unmap(temporary, length);
                    final long t5 = System.nanoTime();
                    steps.add("to " + newSize / KB + " KB: address " + (temporary.address() % thp == 0 ? "" : "not ") +
                            "aligned, MADV_HUGEPAGE " + hugepage + ", populate " + populate + ", ShmemHugePages +" +
                            (shmemHugePages() - hugeBefore) / KB + " KB, " + micros(t5 - t0) + " (mmap " +
                            micros(t1 - t0) + ", madvise " + micros(t2 - t1) + ", ftruncate " + micros(t3 - t2) +
                            ", populate " + micros(t4 - t3) + ", munmap " + micros(t5 - t4) + ")");
                    size = newSize;
                }
                final MemorySegment mapping = Native.mapAligned(arena, fd, 4 * thp, thp, true);
                steps.add("new mapping of 4 huge pages: " + advise(mapping, Advice.NONE, Native.MADV_POPULATE_WRITE));
                Native.unmap(mapping, 4 * thp);
                return String.join("; ", steps);
            } finally {
                Native.close(fd);
            }
        } finally {
            Files.deleteIfExists(file);
        }
    }

    /** The same growth as {@link #provisionedUnaligned} through fallocate, for the time it takes */
    private static String fallocatedGrowth(final Path file, final long thp) throws Throwable {
        final int fd = Native.open(file, Native.O_RDWR | Native.O_CREAT);
        try {
            final List<String> steps = new ArrayList<>();
            final long hugeBefore = shmemHugePages();
            for (final long newSize : new long[] {2 * thp + 64 * KB, 4 * thp + 64 * KB}) {
                final long start = System.nanoTime();
                final String result = Native.result(Native.fallocate(fd, newSize));
                final long nanos = System.nanoTime() - start;
                steps.add("to " + newSize / KB + " KB: fallocate " + result + ", ShmemHugePages +" +
                        (shmemHugePages() - hugeBefore) / KB + " KB, " + micros(nanos));
            }
            return String.join("; ", steps);
        } finally {
            Native.close(fd);
            Files.deleteIfExists(file);
        }
    }

    private static String micros(final long nanos) {
        return String.format("%.0f µs", nanos / 1e3);
    }

    private static String provisioned(final Path file, final long thp, final boolean allocate,
                                      final Advice advice) throws Throwable {
        try (Arena arena = Arena.ofConfined()) {
            final int fd = Native.createFile(file, ADVICE_SIZE, false);
            try {
                final List<String> steps = new ArrayList<>();
                final long hugeBefore = shmemHugePages();
                final MemorySegment temporary = Native.mapAligned(arena, fd, ADVICE_SIZE, thp, true);
                steps.add("temporary: " + advise(temporary, Advice.HUGEPAGE, Native.MADV_POPULATE_WRITE));
                Native.unmap(temporary, ADVICE_SIZE);
                steps.add("unmapped: ShmemHugePages +" + (shmemHugePages() - hugeBefore) / KB + " KB");
                if (allocate) {
                    final String result = Native.result(Native.fallocate(fd, ADVICE_SIZE));
                    steps.add("fallocate " + result + ": ShmemHugePages +" + (shmemHugePages() - hugeBefore) / KB +
                            " KB");
                }
                final MemorySegment mapping = Native.mapAligned(arena, fd, ADVICE_SIZE, thp, true);
                steps.add("new mapping: " + advise(mapping, advice, Native.MADV_POPULATE_WRITE));
                Native.unmap(mapping, ADVICE_SIZE);
                return String.join("; ", steps);
            } finally {
                Native.close(fd);
            }
        } finally {
            Files.deleteIfExists(file);
        }
    }

    /** Populates a mapping of a file larger than the space left on a tmpfs, with or without advice */
    private static String populateFull(final Arena arena, final Path file, final Advice advice) throws Throwable {
        final int fd = Native.createFile(file, ADVICE_SIZE, false);
        try {
            final MemorySegment mapping = Native.mapAligned(arena, fd, ADVICE_SIZE, thpSize(), true);
            System.out.println("mapped");
            return advise(mapping, advice, Native.MADV_POPULATE_WRITE) + ", file " + mb(Files.size(file));
        } finally {
            Native.close(fd);
        }
    }

    //--- msync of small writes ---

    /** The cost of msync after each small write, as an appender syncing every entry, with 4 KB and huge pages */
    private static void msyncSmallWrites(final Report report, final Path dir) throws Throwable {
        final long thp = thpSize();
        for (final Advice advice : List.of(Advice.NONE, Advice.HUGEPAGE)) {
            report.row("msync: " + MSYNC_WRITES + " writes of " + MSYNC_WRITE_LENGTH + " bytes in a row, each " +
                    "synced, " + (advice == Advice.NONE ? "no advice" : advice.label) + " before populating",
                    msyncWrites(dir.resolve("msync"), thp, advice));
        }
    }

    private static String msyncWrites(final Path file, final long thp, final Advice advice) throws Throwable {
        try (Arena arena = Arena.ofConfined()) {
            final int fd = Native.createFile(file, ADVICE_SIZE, false);
            final MemorySegment mapping;
            try {
                mapping = Native.mapAligned(arena, fd, ADVICE_SIZE, thp, true);
            } finally {
                Native.close(fd);
            }
            if (advice.before()) {
                Native.madvise(mapping, ADVICE_SIZE, advice.value);
            }
            Native.madvise(mapping, ADVICE_SIZE, Native.MADV_POPULATE_WRITE);
            final String pages = Smaps.hugeFields(mapping.address());
            final int cleaned = Native.msync(mapping, 0, ADVICE_SIZE);
            if (cleaned != 0) {
                return "msync of the populated file " + Native.result(cleaned);
            }
            final long pageSize = Native.pageSize();
            final long dirtiedBefore = IoStats.writeBytes();
            long maxNanos = 0;
            final long start = System.nanoTime();
            for (int i = 0; i < MSYNC_WRITES; i++) {
                final long offset = (long) i * MSYNC_WRITE_LENGTH;
                mapping.asSlice(offset, MSYNC_WRITE_LENGTH).fill((byte) (i + 1));
                final long syncStart = System.nanoTime();
                final long from = offset & -pageSize;
                final int errno = Native.msync(mapping, from, offset + MSYNC_WRITE_LENGTH - from);
                if (errno != 0) {
                    return "msync " + Native.result(errno);
                }
                maxNanos = Math.max(maxNanos, System.nanoTime() - syncStart);
            }
            final long nanos = System.nanoTime() - start;
            final long dirtied = IoStats.writeBytes() - dirtiedBefore;
            Native.unmap(mapping, ADVICE_SIZE);
            return String.format("%.2f ms in all, at most %.2f ms per msync, %s dirtied (write_bytes); %s",
                    nanos / 1e6, maxNanos / 1e6, dirtiedBefore < 0 ? "n/a" : dirtied / KB + " KB", pages);
        } finally {
            Files.deleteIfExists(file);
        }
    }

    //--- write protection by msync ---

    /**
     * The pages msync write-protects after the range synced, as the queue's syncer leaves out the pages an appender
     * writes: none if per page, else the rest of the folio of the range's end (large folios)
     */
    private static void msyncWriteProtection(final Report report, final Path dir) throws Throwable {
        for (final boolean populate : List.of(true, false)) {
            final String written = populate ? "MADV_POPULATE_WRITE" : "each page written";
            for (final long syncEnd : List.of(MB, MB + 20 * KB)) {
                report.row("msync write protection: fallocate " + mb(PROTECTION_SIZE) + ", " + written +
                        ", msync of the first " + syncEnd / KB + " KB, then a write per page after it",
                        msyncProtection(dir.resolve("protection"), populate, syncEnd));
            }
            report.row("msync write protection: as above, " + written + ", without msync (control)",
                    msyncProtection(dir.resolve("protection"), populate, 0));
            report.row("msync write protection: folios of a file of " + mb(PROTECTION_SIZE) + ", " + written +
                    ", each found by msync of its first page and writing the pages after it until one does not fault",
                    folioSizes(dir.resolve("protection"), populate));
        }
    }

    /**
     * The sizes of the folios of a file, each starting at the end of the previous one, written to its end by the pages
     * faulting after msync of its first page; a first page not faulting counts as unprotected
     */
    private static String folioSizes(final Path file, final boolean populate) throws Throwable {
        final long pageSize = Native.pageSize();
        try (Arena arena = Arena.ofConfined()) {
            final MemorySegment mapping = Native.createAndMap(arena, file, PROTECTION_SIZE, true);
            final MemorySegment usage = arena.allocate(Native.RUSAGE_LENGTH);
            try {
                if (populate) {
                    final int errno = Native.madvise(mapping, PROTECTION_SIZE, Native.MADV_POPULATE_WRITE);
                    if (errno != 0) {
                        return "MADV_POPULATE_WRITE " + Native.result(errno);
                    }
                } else {
                    for (long page = 0; page < PROTECTION_SIZE; page += pageSize) {
                        mapping.set(JAVA_BYTE, page, (byte) 1);
                    }
                }
                //NOTE: sizes in KB with their counts, in the order found
                final Map<Long, Integer> folios = new LinkedHashMap<>();
                int unprotected = 0;
                long start = 0;
                while (start < PROTECTION_SIZE) {
                    final int errno = Native.msync(mapping, start, pageSize);
                    if (errno != 0) {
                        return "msync " + Native.result(errno);
                    }
                    long end = start;
                    long faults = Native.threadMinorFaults(usage);
                    while (end < PROTECTION_SIZE) {
                        mapping.set(JAVA_BYTE, end, (byte) 2);
                        final long after = Native.threadMinorFaults(usage);
                        if (after == faults) {
                            break;
                        }
                        faults = after;
                        end += pageSize;
                    }
                    if (end == start) {
                        unprotected++;
                        start += pageSize;
                    } else {
                        folios.merge((end - start) / KB, 1, Integer::sum);
                        start = end;
                    }
                }
                final StringBuilder result = new StringBuilder();
                folios.forEach((size, count) -> result.append(result.isEmpty() ? "" : ", ")
                        .append(count).append(" × ").append(size).append(" KB"));
                return (result.isEmpty() ? "none found" : result) +
                        (unprotected == 0 ? "" : "; " + unprotected + " pages not write-protected by msync");
            } finally {
                Native.unmap(mapping, PROTECTION_SIZE);
            }
        } finally {
            Files.deleteIfExists(file);
        }
    }

    /** The pages after the synced range that fault when written, with a sync end of 0 syncing nothing */
    private static String msyncProtection(final Path file, final boolean populate, final long syncEnd)
            throws Throwable {
        final long pageSize = Native.pageSize();
        try (Arena arena = Arena.ofConfined()) {
            final MemorySegment mapping = Native.createAndMap(arena, file, PROTECTION_SIZE, true);
            final MemorySegment usage = arena.allocate(Native.RUSAGE_LENGTH);
            try {
                if (populate) {
                    final int errno = Native.madvise(mapping, PROTECTION_SIZE, Native.MADV_POPULATE_WRITE);
                    if (errno != 0) {
                        return "MADV_POPULATE_WRITE " + Native.result(errno);
                    }
                } else {
                    for (long page = 0; page < PROTECTION_SIZE; page += pageSize) {
                        mapping.set(JAVA_BYTE, page, (byte) 1);
                    }
                }
                final long from = syncEnd == 0 ? MB : syncEnd;
                if (syncEnd > 0) {
                    final int errno = Native.msync(mapping, 0, syncEnd);
                    if (errno != 0) {
                        return "msync " + Native.result(errno);
                    }
                }
                //NOTE: the faults of each page written, no allocation in between
                final long[] faulted = new long[(int) ((PROTECTION_SIZE - from) / pageSize)];
                int count = 0;
                long faults = Native.threadMinorFaults(usage);
                for (long page = from; page < PROTECTION_SIZE; page += pageSize) {
                    mapping.set(JAVA_BYTE, page, (byte) 2);
                    final long after = Native.threadMinorFaults(usage);
                    if (after != faults) {
                        faulted[count++] = page - from;
                    }
                    faults = after;
                }
                return count + " of " + faulted.length + " pages faulted" +
                        (count == 0 ? "" : ": " + ranges(faulted, count, pageSize) + " after the synced range");
            } finally {
                Native.unmap(mapping, PROTECTION_SIZE);
            }
        } finally {
            Files.deleteIfExists(file);
        }
    }

    /** The offsets as ranges in KB, e.g. +0..+60 KB, +64 KB */
    private static String ranges(final long[] offsets, final int count, final long pageSize) {
        final StringBuilder ranges = new StringBuilder();
        int i = 0;
        while (i < count && ranges.length() < 200) {
            int j = i;
            while (j + 1 < count && offsets[j + 1] == offsets[j] + pageSize) {
                j++;
            }
            ranges.append(ranges.isEmpty() ? "" : ", ").append('+').append(offsets[i] / KB)
                    .append(j > i ? "..+" + offsets[j] / KB : "").append(" KB");
            i = j + 1;
        }
        return i < count ? ranges + ", ..." : ranges.toString();
    }

    /** The bytes this process caused to be written to storage, counted when pages are dirtied, -1 if unknown */
    private enum IoStats {
        ;

        static long writeBytes() {
            try {
                for (final String line : Files.readAllLines(Path.of("/proc/self/io"))) {
                    if (line.startsWith("write_bytes:")) {
                        return Long.parseLong(line.substring("write_bytes:".length()).strip());
                    }
                }
            } catch (final IOException e) {
                //unknown
            }
            return -1;
        }
    }

    /** A huge page advice given before populating a mapping, or a collapse after */
    private enum Advice {
        NONE("", 0),
        HUGEPAGE("MADV_HUGEPAGE", Native.MADV_HUGEPAGE),
        NOHUGEPAGE("MADV_NOHUGEPAGE", Native.MADV_NOHUGEPAGE),
        COLLAPSE("MADV_COLLAPSE", Native.MADV_COLLAPSE);

        final String label;
        final int value;

        Advice(final String label, final int value) {
            this.label = label;
            this.value = value;
        }

        boolean before() {
            return this == HUGEPAGE || this == NOHUGEPAGE;
        }

        String steps(final String populate) {
            return switch (this) {
                case NONE -> populate + " only";
                case COLLAPSE -> populate + ", then " + label;
                default -> label + ", then " + populate;
            };
        }
    }

    //--- checks in a child JVM ---

    /** Runs a check that may crash the JVM in a child JVM, returning its result line, or how it ended */
    private static String childCheck(final String check, final Path dir, final long hugePageSize) throws Throwable {
        final List<String> command = new ArrayList<>();
        command.add(ProcessHandle.current().info().command().orElse("java"));
        for (final String argument : ProcessHandle.current().info().arguments().orElseThrow()) {
            command.add(argument);
            if (argument.endsWith(".java")) {
                break;
            }
        }
        command.addAll(List.of(CHILD, check, dir.toString(), Long.toString(hugePageSize)));
        final Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        final boolean ended = process.waitFor(60, TimeUnit.SECONDS);
        if (!ended) {
            process.destroyForcibly().waitFor();
        }
        Files.deleteIfExists(dir.resolve(check));//frees its huge pages, also if the child crashed
        if (!ended) {
            return "timed out after 60 s";
        }
        final List<String> lines = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8)
                .lines().toList();
        for (final String line : lines) {
            if (line.startsWith("RESULT ")) {
                return line.substring("RESULT ".length());
            }
        }
        final String signal = switch (process.exitValue()) {
            case 134 -> " (SIGABRT)";
            case 135 -> " (SIGBUS)";
            case 139 -> " (SIGSEGV)";
            default -> "";
        };
        final String crash = lines.stream().filter(line -> line.contains("SIGBUS") || line.contains("SIGSEGV") ||
                line.contains("Error")).findFirst().orElse(lines.isEmpty() ? "" : lines.get(lines.size() - 1));
        return "child ended with exit code " + process.exitValue() + signal + ": " + crash.strip();
    }

    private static void child(final String check, final Path dir, final long hps) throws Throwable {
        String result;
        try (Arena arena = Arena.ofConfined()) {
            result = switch (check) {
                case "mapOverlapInFile" -> {
                    final int fd = Native.createFile(dir.resolve(check), 2 * hps, true);
                    final MemorySegment mapping = Native.map(arena, fd, 0, hps + OVERLAP, true);
                    mapping.set(JAVA_BYTE, hps + OVERLAP - 1, (byte) 1);
                    yield "mapped and touched";
                }
                case "mapOverlapBeyondFile" -> {
                    final int fd = Native.createFile(dir.resolve(check), hps, true);
                    final MemorySegment mapping = Native.map(arena, fd, 0, hps + OVERLAP, true);
                    System.out.println("mapped");
                    mapping.set(JAVA_BYTE, hps + 4 * KB, (byte) 1);
                    yield "mapped and touched beyond the file end without a fault";
                }
                case "mapUnalignedOffset" -> {
                    final int fd = Native.createFile(dir.resolve(check), 2 * hps, true);
                    yield Native.mapResult(fd, OVERLAP, hps);
                }
                case "unmapUnalignedLength" -> {
                    final int fd = Native.createFile(dir.resolve(check), 2 * hps, true);
                    final MemorySegment mapping = Native.map(arena, fd, 0, 2 * hps, true);
                    yield Native.result(Native.munmap(mapping, hps + OVERLAP));
                }
                case "mapExhaustedPool" -> {
                    final long pages = freeHugePages() + 1;
                    final int fd = Native.createFile(dir.resolve(check), pages * hps, false);
                    final String mapped = Native.mapResult(fd, 0, pages * hps);
                    if (!mapped.equals("ok")) {
                        yield "mmap of " + pages + " pages: " + mapped;
                    }
                    final MemorySegment mapping = Native.map(arena, fd, 0, pages * hps, true);
                    System.out.println("mapped " + pages + " pages");
                    touchPages(mapping, pages * hps, hps);
                    yield "mapped and touched " + pages + " pages without a fault";
                }
                case "fallocateExhaustedPool" -> {
                    final long pages = freeHugePages() + 1;
                    yield pages + " pages: " + Native.fallocateResult(dir.resolve(check), pages * hps);
                }
                case "touchTruncated" -> {
                    final Path file = dir.resolve(check);
                    final int fd = Native.createFile(file, hps, true);
                    final MemorySegment mapping = Native.map(arena, fd, 0, hps, true);
                    Native.truncate(fd, 0);
                    System.out.println("mapped and truncated");
                    mapping.set(JAVA_BYTE, 0, (byte) 1);
                    yield "touched without a fault";
                }
                case "tryLockExclusive" -> tryLock(dir.resolve(LOCK_FILE), false);
                case "tryLockShared" -> tryLock(dir.resolve(LOCK_FILE), true);
                case "populateFull" -> populateFull(arena, dir.resolve(check), Advice.NONE);
                case "populateFullAdvised" -> populateFull(arena, dir.resolve(check), Advice.HUGEPAGE);
                default -> throw new IllegalArgumentException("Unknown check: " + check);
            };
        } catch (final Throwable t) {
            result = "threw " + t;
        }
        System.out.println("RESULT " + result);
    }

    //--- helpers ---

    /** The transparent huge page size, 2 MB if unknown */
    private static long thpSize() {
        final String size = readOrNa("/sys/kernel/mm/transparent_hugepage/hpage_pmd_size");
        return size.equals("n/a") ? 2 * MB : Long.parseLong(size);
    }

    private static long shmemHugePages() throws IOException {
        return parseSize(meminfo().get("ShmemHugePages").replace(" kB", "K"));
    }

    private static long freeHugePages() throws IOException {
        final Map<String, String> meminfo = meminfo();
        return Long.parseLong(meminfo.get("HugePages_Free")) - Long.parseLong(meminfo.get("HugePages_Rsvd"));
    }

    private static Map<String, String> meminfo() throws IOException {
        final Map<String, String> values = new LinkedHashMap<>();
        for (final String line : Files.readAllLines(Path.of("/proc/meminfo"))) {
            final int colon = line.indexOf(':');
            values.put(line.substring(0, colon), line.substring(colon + 1).strip());
        }
        return values;
    }

    private static long parseSize(final String size) {
        final String value = size.strip().toUpperCase();
        final char unit = value.charAt(value.length() - 1);
        final long factor = switch (unit) {
            case 'K' -> KB;
            case 'M' -> MB;
            case 'G' -> 1024 * MB;
            default -> 1;
        };
        return Long.parseLong(factor == 1 ? value : value.substring(0, value.length() - 1)) * factor;
    }

    private static String mb(final long bytes) {
        return bytes / MB + " MB";
    }

    private static String read(final String file) throws IOException {
        return Files.readString(Path.of(file)).strip();
    }

    private static String readOrNa(final String file) {
        try {
            return read(file);
        } catch (final IOException e) {
            return "n/a";
        }
    }

    private static void deleteAll(final Path dir) throws IOException {
        try (var files = Files.list(dir)) {
            for (final Path file : files.toList()) {
                Files.deleteIfExists(file);
            }
        }
        Files.deleteIfExists(dir);
    }

    @FunctionalInterface
    private interface Action {
        void run() throws Throwable;
    }

    /** Elapsed time and page faults of the process while an action runs */
    private record Measurement(long nanos, long minorFaults, long majorFaults) {
        static Measurement of(final Action action) throws Throwable {
            final long[] faults = processFaults();
            final long start = System.nanoTime();
            action.run();
            final long nanos = System.nanoTime() - start;
            final long[] after = processFaults();
            return new Measurement(nanos, after[0] - faults[0], after[1] - faults[1]);
        }

        /** Fields 10 and 12 of /proc/self/stat, counting the fields after the command name in parentheses from 3 */
        private static long[] processFaults() throws IOException {
            final String stat = Files.readString(Path.of("/proc/self/stat"));
            final String[] fields = stat.substring(stat.lastIndexOf(')') + 2).split(" ");
            return new long[] {Long.parseLong(fields[7]), Long.parseLong(fields[9])};
        }

        @Override
        public String toString() {
            return String.format("%.2f ms, %d minor faults", nanos / 1e6, minorFaults) +
                    (majorFaults == 0 ? "" : ", " + majorFaults + " major faults");
        }
    }

    private record Mount(String point, String type, String options) {
        static List<Mount> all() throws IOException {
            final List<Mount> mounts = new ArrayList<>();
            for (final String line : Files.readAllLines(Path.of("/proc/self/mounts"))) {
                final String[] fields = line.split(" ");
                mounts.add(new Mount(fields[1].replace("\\040", " "), fields[2], fields[3]));
            }
            return mounts;
        }

        /** The mount containing the directory: the one with the longest mount point that is a prefix of it */
        static Mount of(final Path dir) throws IOException {
            final String path = dir.toRealPath().toString();
            Mount best = new Mount("/", "unknown", "");
            for (final Mount mount : all()) {
                final boolean contains = path.equals(mount.point()) ||
                        path.startsWith(mount.point().endsWith("/") ? mount.point() : mount.point() + "/");
                if (contains && mount.point().length() >= best.point().length()) {
                    best = mount;
                }
            }
            return best;
        }

        boolean hasHugeOption() {
            final String huge = option("huge");
            return huge != null && !huge.equals("never");
        }

        String option(final String name) {
            for (final String option : options.split(",")) {
                if (option.startsWith(name + "=")) {
                    return option.substring(name.length() + 1);
                }
            }
            return null;
        }
    }

    /** The huge page fields of the mapping at an address in /proc/self/smaps */
    private enum Smaps {
        ;

        static String hugeFields(final long address) throws IOException {
            final String start = Long.toHexString(address);
            final StringBuilder fields = new StringBuilder();
            boolean inMapping = false;
            for (final String line : Files.readAllLines(Path.of("/proc/self/smaps"))) {
                if (!line.contains(":") || line.matches("^[0-9a-f]+-[0-9a-f]+ .*")) {
                    inMapping = line.startsWith(start + "-");
                } else if (inMapping && (line.startsWith("ShmemPmdMapped") || line.startsWith("FilePmdMapped") ||
                        line.startsWith("AnonHugePages") || line.startsWith("THPeligible"))) {
                    fields.append(fields.isEmpty() ? "" : ", ").append(line.replaceAll("\\s+", " "));
                }
            }
            return fields.isEmpty() ? "mapping not found in smaps" : fields.toString();
        }
    }

    private static final class Report {
        private final StringBuilder text = new StringBuilder("# Huge page and madvise check\n");

        void section(final String title) {
            text.append("\n## ").append(title).append("\n\n| Check | Result |\n|---|---|\n");
            System.err.println("\n== " + title);
        }

        void row(final String check, final String result) {
            text.append("| ").append(check).append(" | ").append(result.replace("|", "\\|")).append(" |\n");
            System.err.println(check + ": " + result);
        }

        void print() throws IOException {
            System.out.println();
            System.out.println(text);
            final String summary = System.getenv("GITHUB_STEP_SUMMARY");
            if (summary != null) {
                Files.writeString(Path.of(summary), text, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
        }
    }

    /** The libc calls of the checks, through FFM, each capturing errno */
    private enum Native {
        ;

        static final int MADV_HUGEPAGE = 14;
        static final int MADV_NOHUGEPAGE = 15;
        static final int MADV_POPULATE_READ = 22;
        static final int MADV_POPULATE_WRITE = 23;
        static final int MADV_COLLAPSE = 25;
        private static final int O_RDONLY = 0;
        private static final int O_RDWR = 2;
        private static final int O_CREAT = 0100;
        private static final int PROT_NONE = 0;
        private static final int PROT_READ = 1;
        private static final int PROT_WRITE = 2;
        private static final int MAP_SHARED = 1;
        private static final int MAP_PRIVATE = 2;
        private static final int MAP_FIXED = 0x10;
        private static final int MAP_ANONYMOUS = 0x20;
        private static final int POSIX_FADV_DONTNEED = 4;
        private static final int MS_SYNC = 4;
        private static final int SC_PAGESIZE = 30;
        private static final int RUSAGE_THREAD = 1;
        /** The length of struct rusage on 64-bit Linux, ru_minflt after two struct timeval and four longs */
        static final long RUSAGE_LENGTH = 144;
        private static final long RU_MINFLT_OFFSET = 64;
        private static final long MAP_FAILED = -1;

        private static final Linker LINKER = Linker.nativeLinker();
        private static final SymbolLookup LIBC = LINKER.defaultLookup();
        private static final StructLayout CALL_STATE = Linker.Option.captureStateLayout();
        private static final VarHandle ERRNO = CALL_STATE.varHandle(MemoryLayout.PathElement.groupElement("errno"));
        private static final MemorySegment STATE = Arena.global().allocate(CALL_STATE);

        private static final MethodHandle OPEN = downcall("open",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT), Linker.Option.firstVariadicArg(2));
        private static final MethodHandle CLOSE = downcall("close", FunctionDescriptor.of(JAVA_INT, JAVA_INT));
        private static final MethodHandle FTRUNCATE = downcall("ftruncate",
                FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_LONG));
        private static final MethodHandle FALLOCATE = downcall("fallocate",
                FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_LONG, JAVA_LONG));
        private static final MethodHandle WRITE = downcall("write",
                FunctionDescriptor.of(JAVA_LONG, JAVA_INT, ADDRESS, JAVA_LONG));
        private static final MethodHandle MMAP = downcall("mmap",
                FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_LONG));
        private static final MethodHandle MUNMAP = downcall("munmap",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG));
        private static final MethodHandle MADVISE = downcall("madvise",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG, JAVA_INT));
        private static final MethodHandle MSYNC = downcall("msync",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG, JAVA_INT));
        private static final MethodHandle FSYNC = downcall("fsync", FunctionDescriptor.of(JAVA_INT, JAVA_INT));
        private static final MethodHandle POSIX_FADVISE = downcall("posix_fadvise",
                FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_INT));
        private static final MethodHandle SYSCONF = downcall("sysconf", FunctionDescriptor.of(JAVA_LONG, JAVA_INT));
        private static final MethodHandle GETRUSAGE = downcall("getrusage",
                FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS));
        private static final MethodHandle STRERROR = LINKER.downcallHandle(LIBC.find("strerror").orElseThrow(),
                FunctionDescriptor.of(ADDRESS, JAVA_INT));

        private static MethodHandle downcall(final String name, final FunctionDescriptor descriptor,
                                             final Linker.Option... options) {
            final Linker.Option[] all = new Linker.Option[options.length + 1];
            all[0] = Linker.Option.captureCallState("errno");
            System.arraycopy(options, 0, all, 1, options.length);
            return LINKER.downcallHandle(LIBC.find(name).orElseThrow(), descriptor, all);
        }

        private static int errno() {
            return (int) ERRNO.get(STATE, 0L);
        }

        /** "ok" for 0, else the errno with its name and message */
        static String result(final int errno) {
            if (errno == 0) {
                return "ok";
            }
            final String name = switch (errno) {
                case 1 -> "EPERM";
                case 11 -> "EAGAIN";
                case 12 -> "ENOMEM";
                case 13 -> "EACCES";
                case 14 -> "EFAULT";
                case 16 -> "EBUSY";
                case 19 -> "ENODEV";
                case 22 -> "EINVAL";
                case 28 -> "ENOSPC";
                case 38 -> "ENOSYS";
                case 95 -> "EOPNOTSUPP";
                default -> "errno " + errno;
            };
            try {
                final MemorySegment message = (MemorySegment) STRERROR.invoke(errno);
                return name + " (" + message.reinterpret(256).getString(0) + ")";
            } catch (final Throwable t) {
                return name;
            }
        }

        static long pageSize() {
            try {
                return (long) SYSCONF.invoke(STATE, SC_PAGESIZE);
            } catch (final Throwable t) {
                throw new IllegalStateException(t);
            }
        }

        static int open(final Path file, final int flags) throws Throwable {
            try (Arena arena = Arena.ofConfined()) {
                final int fd = (int) OPEN.invoke(STATE, arena.allocateFrom(file.toString()), flags, 0644);
                if (fd < 0) {
                    throw new IOException("open " + file + ": " + result(errno()));
                }
                return fd;
            }
        }

        static void close(final int fd) throws Throwable {
            final int ignored = (int) CLOSE.invoke(STATE, fd);
        }

        /** Creates a file of the given size, allocated through fallocate or else truncated to it, returning its fd */
        static int createFile(final Path file, final long size, final boolean allocate) throws Throwable {
            final int fd = open(file, O_RDWR | O_CREAT);
            if (allocate && (int) FALLOCATE.invoke(STATE, fd, 0, 0L, size) == 0) {
                return fd;
            }
            truncate(fd, size);
            return fd;
        }

        static void truncate(final int fd, final long size) throws Throwable {
            if ((int) FTRUNCATE.invoke(STATE, fd, size) != 0) {
                throw new IOException("ftruncate to " + size + ": " + result(errno()));
            }
        }

        static String truncateResult(final Path file, final long size) throws Throwable {
            final int fd = open(file, O_RDWR | O_CREAT);
            try {
                final int ok = (int) FTRUNCATE.invoke(STATE, fd, size);
                final String result = ok == 0 ? "ok" : result(errno());
                return result + ", file size " + Files.size(file);
            } finally {
                close(fd);
            }
        }

        static String writeResult(final Path file, final long length) throws Throwable {
            final int fd = open(file, O_RDWR | O_CREAT);
            try (Arena arena = Arena.ofConfined()) {
                final long written = (long) WRITE.invoke(STATE, fd, arena.allocate(length), length);
                return written < 0 ? result(errno()) : "ok, " + written + " bytes written";
            } finally {
                close(fd);
            }
        }

        static String fallocateResult(final Path file, final long length) throws Throwable {
            try {
                return fallocateKeeping(file, length);
            } finally {
                Files.deleteIfExists(file);
            }
        }

        /** Allocates the file's space, keeping the file, so that its huge pages can be counted */
        static int fallocate(final int fd, final long length) throws Throwable {
            return (int) FALLOCATE.invoke(STATE, fd, 0, 0L, length) == 0 ? 0 : errno();
        }

        static String fallocateKeeping(final Path file, final long length) throws Throwable {
            final int fd = open(file, O_RDWR | O_CREAT);
            try {
                return (int) FALLOCATE.invoke(STATE, fd, 0, 0L, length) == 0 ? "ok" : result(errno());
            } finally {
                close(fd);
            }
        }

        static MemorySegment map(final Arena arena, final int fd, final long offset, final long length,
                                 final boolean writable) throws Throwable {
            final int protection = writable ? PROT_READ | PROT_WRITE : PROT_READ;
            final MemorySegment address = (MemorySegment) MMAP.invoke(STATE, MemorySegment.NULL, length, protection,
                    MAP_SHARED, fd, offset);
            if (address.address() == MAP_FAILED) {
                throw new IOException("mmap of " + length + " bytes at " + offset + ": " + result(errno()));
            }
            return address.reinterpret(length, arena, null);
        }

        /** Maps the file at an address aligned as given, reserving the range first and mapping into it */
        static MemorySegment mapAligned(final Arena arena, final int fd, final long length, final long alignment,
                                        final boolean writable) throws Throwable {
            final long reserved = length + alignment;
            final MemorySegment reservation = (MemorySegment) MMAP.invoke(STATE, MemorySegment.NULL, reserved,
                    PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0L);
            if (reservation.address() == MAP_FAILED) {
                throw new IOException("mmap reserving " + reserved + " bytes: " + result(errno()));
            }
            final long start = reservation.address();
            final long aligned = (start + alignment - 1) & -alignment;
            final int protection = writable ? PROT_READ | PROT_WRITE : PROT_READ;
            final MemorySegment address = (MemorySegment) MMAP.invoke(STATE, MemorySegment.ofAddress(aligned),
                    length, protection, MAP_SHARED | MAP_FIXED, fd, 0L);
            if (address.address() == MAP_FAILED) {
                final String error = result(errno());
                unmap(reservation, reserved);
                throw new IOException("mmap of " + length + " bytes at an aligned address: " + error);
            }
            if (aligned > start) {
                unmap(MemorySegment.ofAddress(start), aligned - start);
            }
            if (start + reserved > aligned + length) {
                unmap(MemorySegment.ofAddress(aligned + length), start + reserved - aligned - length);
            }
            return address.reinterpret(length, arena, null);
        }

        /** Syncs a page-aligned range of the mapping to disk, returning 0 or the errno */
        static int msync(final MemorySegment mapping, final long offset, final long length) throws Throwable {
            return (int) MSYNC.invoke(STATE, mapping.asSlice(offset), length, MS_SYNC) == 0 ? 0 : errno();
        }

        /** Writes the file's pages to disk and drops them from the page cache, where the file system can */
        static String evict(final int fd, final long length) throws Throwable {
            if ((int) FSYNC.invoke(STATE, fd) != 0) {
                return "fsync " + result(errno());
            }
            final int error = (int) POSIX_FADVISE.invoke(STATE, fd, 0L, length, POSIX_FADV_DONTNEED);
            return error == 0 ? "evicted" : "posix_fadvise " + result(error);
        }

        static String mapResult(final int fd, final long offset, final long length) throws Throwable {
            final MemorySegment address = (MemorySegment) MMAP.invoke(STATE, MemorySegment.NULL, length,
                    PROT_READ | PROT_WRITE, MAP_SHARED, fd, offset);
            if (address.address() == MAP_FAILED) {
                return result(errno());
            }
            final int ignored = (int) MUNMAP.invoke(STATE, address, length);
            return "ok";
        }

        static MemorySegment createAndMap(final Arena arena, final Path file, final long size,
                                          final boolean allocate) throws Throwable {
            final int fd = createFile(file, size, allocate);
            try {
                return map(arena, fd, 0, size, true);
            } finally {
                close(fd);
            }
        }

        static MemorySegment mapReadOnly(final Arena arena, final Path file, final long size) throws Throwable {
            final int fd = open(file, O_RDONLY);
            try {
                return map(arena, fd, 0, size, false);
            } finally {
                close(fd);
            }
        }

        static int munmap(final MemorySegment mapping, final long length) throws Throwable {
            return (int) MUNMAP.invoke(STATE, mapping, length) == 0 ? 0 : errno();
        }

        static void unmap(final MemorySegment mapping, final long length) throws Throwable {
            final int errno = munmap(mapping, length);
            if (errno != 0) {
                throw new IOException("munmap: " + result(errno));
            }
        }

        /** The minor faults of the calling thread, through getrusage into the given struct rusage */
        static long threadMinorFaults(final MemorySegment usage) throws Throwable {
            if ((int) GETRUSAGE.invoke(STATE, RUSAGE_THREAD, usage) != 0) {
                throw new IOException("getrusage: " + result(errno()));
            }
            return usage.get(JAVA_LONG, RU_MINFLT_OFFSET);
        }

        static int madvise(final MemorySegment mapping, final long length, final int advice) throws Throwable {
            return (int) MADVISE.invoke(STATE, mapping, length, advice) == 0 ? 0 : errno();
        }
    }
}
