# JVM options
Contents:
* [Required](#required)
* [Optional features](#optional-features)
  * [Native access](#native-access)
  * [Zero fill](#zero-fill)
  * [Pre-touching](#pre-touching)
  * [Huge page advice](#huge-page-advice)
* [Building and benchmarks](#building-and-benchmarks)

mmap runs on Java 17 or later. It needs one JVM option in all cases, and further ones only for optional features.

## Required
```
--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED
```
`--add-opens=java.base/jdk.internal.misc=ALL-UNNAMED` works too. Without it, creating the first mapping or queue fails
with an `IllegalAccessError`.

The option gives mmap access to `jdk.internal.misc.Unsafe`, used for:
* the default memory access of the memory buffers (`mmap.core.memoryAccess=UNSAFE`)
* the OS page size, and touching pages when mapping ahead
* the JDK's trusted lookup, which reaches the JDK internals for mapping files without opening further packages:

| JDK internal | Used for | Java |
|---|---|---|
| `sun.nio.ch.FileChannelImpl.map0` and `unmap0` | mapping and unmapping file regions | 17 |
| `sun.nio.ch.FileDispatcher.map` and `unmap` | mapping and unmapping file regions | 21+ |
| `sun.nio.ch.FileChannelImpl.initIDs()` | the granularity of mappings, which region sizes must be a multiple of | 17 |
| `sun.nio.ch.FileDispatcher.allocationGranularity()` | ditto | 21+ |
| `sun.nio.ch.FileDispatcher.lock` and `release`, reached through the fields `fd` and `nd` of `FileChannelImpl` | locking files without allocating, the same OS lock as `FileChannel.lock` | 17+ |
| `sun.nio.ch.FileKey.create` and its fields `st_ino` (Linux, macOS) or `nFileIndexHigh` and `nFileIndexLow` (Windows, `long` before Java 25, `int` since) | the ID of a queue's sync file, to detect a copy of the queue when it is opened (see [crash recovery](crash-recovery.md#copies)) | 17+ |
| `java.nio.MappedMemoryUtils.force` | syncing a range of a mapping to disk without allocating (`MutableMapping.sync`), as `MappedByteBuffer.force(..)` does | 17+ |
| `java.io.FileDescriptor.fd` | the file descriptor number, for allocating file space with `fallocate` (see [Zero fill](#zero-fill)) and reading the birth time of a queue's sync file with `statx` | 22+, Linux |
| `java.util.zip.CRC32.updateByteBuffer0` and `CRC32C.updateDirectByteBuffer` | CRC-32 and CRC-32C checksums of direct memory (`Checksums`) through the JIT compiler's intrinsics, without allocating; without access, computed in Java, about 10 times slower | 17+ |

The option is required also when memory is accessed through the Foreign Function and Memory API (FFM, see below). Not
needing JDK internals at all with FFM on Java 22 or later is planned for a 3.x release, mapping files through the public
`FileChannel.map(.., Arena)` and querying the page size through FFM; only the native access option would then be needed.

Besides, mmap reads the boot ID of the host once per JVM, to detect a queue writer of another host, or a stale lock, on
a network file system (see [crash recovery](crash-recovery.md#network-file-systems)): from
`/proc/sys/kernel/random/boot_id` on Linux, by running `sysctl -n kern.bootsessionuuid` on macOS, and `reg query`
of the machine GUID and the boot count on Windows. It needs no JVM option; if the boot ID cannot be read, the check is
skipped.

## Optional features

| Feature | Java, platform | JVM option | Without it |
|---|---|---|---|
| Memory access through FFM (`-Dmmap.core.memoryAccess=FFM`) | 22+ | `--enable-native-access=ALL-UNNAMED` | warning by the JVM, see below |
| ditto, wrapping byte buffers without allocating | 22+ | `--add-opens=java.base/java.nio=ALL-UNNAMED` | warning once, then a memory segment is allocated per wrap or copy |
| CPU pinning through FFM (`mmap.core.threadAffinity`, `AUTO` or `FFM`) | 22+, Linux | `--enable-native-access=ALL-UNNAMED` | warning by the JVM, see below |
| CPU pinning through Agrona (`AUTO` or `AGRONA`, Agrona on the class path) | 17+, Linux on x86_64 or aarch64 | `--enable-native-access=ALL-UNNAMED` on Java 24+ | warning by the JVM on Java 24+, see below |
| CPU pinning through the `taskset` command (`AUTO` or `TASKSET`) | 17+, Linux | none | |
| Zero fill through `fallocate` (`FileInitialiser.ZERO`, `mmap.mapping.zeroFill`) | 22+, Linux | `--enable-native-access=ALL-UNNAMED` | zeros are written, see [Zero fill](#zero-fill) |
| Pre-touching through `madvise` (`mmap.mapping.preTouch`) | 22+, Linux 5.14+ | `--enable-native-access=ALL-UNNAMED` | writable pages are touched, read-only ones not, see [Pre-touching](#pre-touching) |
| Transparent huge pages through `madvise` (`mmap.mapping.hugePageAdvice`) | 22+, Linux | `--enable-native-access=ALL-UNNAMED` | no advice, the kernel decides by its settings, see [Huge page advice](#huge-page-advice) |
| Birth time of a queue's sync file through `statx`, to tell a restored copy from the queue (see [crash recovery](crash-recovery.md#sync-file)) | 22+, Linux | `--enable-native-access=ALL-UNNAMED` | not read, without a warning: only the inode number is compared |

An executable jar can set the options in its manifest instead: `Add-Exports: java.base/jdk.internal.misc`,
`Add-Opens: java.base/java.nio` and `Enable-Native-Access: ALL-UNNAMED`.

### Native access
FFM and Agrona call native code: FFM through restricted methods, Agrona through JNI. The JVM warns about native access
not enabled with `--enable-native-access`, for FFM since Java 22 and for JNI since Java 24
([JEP 472](https://openjdk.org/jeps/472)). A future JDK will deny it by default, unless enabled with the option, which
remains the supported way to allow it; the FFM API itself is final. Without the option once it is denied:
* memory access through FFM fails when the first memory buffer is used
* CPU pinning in mode `AUTO` falls back to the next backend, ultimately `taskset`, so threads are still pinned; in mode
  `FFM` or `AGRONA`, threads run unpinned and the error listener gets a warning
* zero fill writes zeros instead of calling `fallocate`, see [Zero fill](#zero-fill)
* pre-touching touches writable pages instead of calling `madvise`, see [Pre-touching](#pre-touching)
* no huge page advice is given, see [Huge page advice](#huge-page-advice)
* the birth time of a queue's sync file is not read, as without the option

### Zero fill
The file initialiser `ZERO` fills new file space with zeros when a file is created or extended, while holding the
file's lock. On Linux with Java 22 or later it allocates the space with `fallocate` through FFM instead of writing
zeros: the space reads as zero, a full disk is still reported when the file is extended, the lock is held for
microseconds rather than about a millisecond per 2 MB, and the zeros are not written to disk before the data. Where
`fallocate` cannot be used, zeros are written as before. The system property `mmap.mapping.zeroFill` selects the mode:

| Situation | `AUTO` (default) | `FALLOCATE` | `WRITE` |
|---|---|---|---|
| Linux, Java 22+, native access enabled | `fallocate` | `fallocate` | zeros |
| Java 22+, native access not enabled | zeros, warning | `fallocate`, warning by the JVM; zeros and a warning once native access is denied | zeros |
| Java 17 to 21 | zeros | zeros, warning | zeros |
| not Linux | zeros | zeros, warning | zeros |
| file system without `fallocate` | zeros | zeros, warning | zeros |

Warnings go to the error listener once per JVM, the one about the file system once per file. A file system without
`fallocate` is detected on the first extension of a file, which is then filled with zeros without trying again.

### Pre-touching
A mapping strategy mapping ahead asynchronously pre-touches the pages of each region it maps ahead, so that the thread
using the region later takes no page faults. On Linux 5.14 or later with Java 22 or later, it populates the pages
with one `madvise` call through FFM: `MADV_POPULATE_WRITE` for writable mappings, `MADV_POPULATE_READ` for read-only
ones, which readers could not pre-touch before, as touching writes. Otherwise it touches every page of a writable
mapping, as before, and leaves read-only ones alone. On a disk, populating 64 MB took about a third of the time of
touching it. The system property `mmap.mapping.preTouch` selects the mode:

| Situation | `AUTO` (default) | `MADVISE` | `TOUCH` |
|---|---|---|---|
| Linux 5.14+, Java 22+, native access enabled | `madvise` | `madvise` | touching |
| Java 22+, native access not enabled | touching, warning | `madvise`, warning by the JVM; touching and a warning once native access is denied | touching |
| Linux before 5.14 | touching | touching, warning | touching |
| Java 17 to 21 | touching | touching, warning | touching |
| not Linux | touching | touching, warning | touching |

"Touching" stands for touching writable pages and leaving read-only ones alone. Warnings go to the error listener
once per JVM. A kernel before 5.14 is detected on the first call, which is not repeated.

### Huge page advice
Linux backs mapped files with transparent huge pages, typically 2 MB, depending on the file system and the kernel's
settings; on `tmpfs` mounted with `huge=advise`, only mappings advised to use them through `madvise`. Huge pages take
fewer page faults and TLB entries. mmap advises every mapping of a file that starts at a multiple of the huge page
size and is at least that long, for instance regions whose size is a multiple of it, as the system property
`mmap.mapping.hugePageAdvice` selects:
* `AUTO` (the default): `MADV_HUGEPAGE` on `tmpfs` mounted with `huge=advise` (not overridden by `deny` or `force` in
  `/sys/kernel/mm/transparent_hugepage/shmem_enabled`), no advice elsewhere: on disk, huge pages make each `msync`
  write back whole huge pages, 2 MB for a few bytes changed (20 to 60 times slower for small synced writes on ext4
  and xfs), and `tmpfs` mounted with `huge=always` uses them anyway
* `OFF`: no advice
* `HUGEPAGE`: `MADV_HUGEPAGE` everywhere, also on disk, not recommended for files synced often, such as queues with
  sync mode `ON`
* `NOHUGEPAGE`: `MADV_NOHUGEPAGE` everywhere, for instance against huge pages on `tmpfs` mounted with `huge=always`

Files on `hugetlbfs` and `ramfs` get no advice. On `tmpfs` mounted with `huge=advise`, `fallocate` allocates small
pages, so when advised to use huge pages, the file initialiser `ZERO` allocates new space through a temporary mapping
advised and populated instead, whose pages stay huge for later mappings; a full `tmpfs` still fails when the file is
extended. Other mounts keep `fallocate`, which allocates huge pages with `huge=always` and `huge=within_size`; with
`huge=within_size` only within the file size, so the huge page at each previous end of a growing file stays in 4 KB
pages, unless the overlap size is a multiple of the huge page size. Other initialisers write through the file, which
allocates small pages. With `LAZY`, pages are allocated when first touched, as huge pages through the advised mappings;
mapping ahead pre-touches whole huge pages only, leaving the start of the next region to its own mapping, which can map
it as a huge page.

| Situation | `AUTO` (default) | `HUGEPAGE`, `NOHUGEPAGE` | `OFF` |
|---|---|---|---|
| Linux, Java 22+, native access enabled | advice on `tmpfs` with `huge=advise` | advice | none |
| Java 22+, native access not enabled | none, warning | advice, warning by the JVM; none and a warning once native access is denied | none |
| kernel without transparent huge pages | none | none, warning | none |
| Java 17 to 21 | none | none, warning | none |
| not Linux | none | none, warning | none |

Warnings go to the error listener once per JVM.

## Building and benchmarks
* The build compiles mmap-core with `--add-exports java.base/jdk.internal.misc=ALL-UNNAMED`, and runs the tests with
  that option and `--enable-native-access=ALL-UNNAMED`.
* The queue latency CLI `mmap-perf` sets its options in the jar manifest; its long list of further options is needed by
  Chronicle Queue, not by mmap. See [Benchmarks](benchmarks.md).
