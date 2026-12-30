# Mappings
Contents:
* [Introduction](#introduction)
* [Quick example](#quick-example)
* [Region overlap](#region-overlap)
* [Huge pages](#huge-pages)
* [Touching ahead](#touching-ahead)
* [Syncing to disk](#syncing-to-disk)
* [Monitoring](#monitoring)
* [Concurrent Access](#concurrent-access)
* [Closing](#closing)

## Introduction
Package `org.tools4j.mmap.mapping.api` contains the mapping types and the `Mappings` factory, the main entry point.
Configuration is in `org.tools4j.mmap.mapping.config`. The low-level mapping engine in `org.tools4j.mmap.mapping.unsafe`
is not intended for use by application code.

`Mappings` has the factory methods for all mapping types and mapping pools. A `Mapping` is a block of a file mapped
into memory for reading, accessed via its `buffer()`, a `MemoryBuffer` of mmap-core; a `MutableMapping` is one also
for writing, its `buffer()` a `MutableMemoryBuffer`. Each kind of mapping has a type for each:

| Kind | For reading | For writing too | Purpose |
|---|---|---|---|
| fixed | `FixedMapping` | `FixedMutableMapping` | a fixed range of the file, from a start to an end position |
| dynamic | `DynamicMapping` | `DynamicMutableMapping` | a slice of the file that can be moved to any position, up to the end of the overlap of the region it lies in (see [Region overlap](#region-overlap)) |
| pool | `MappingPool` | `MutableMappingPool` | many dynamic mappings of the same file, sharing their mapped regions |

Moves of a dynamic mapping map the length last requested: by default `DynamicMapping.STRETCH_LENGTH`, all bytes to the
end of the overlap, and an explicit length exactly, throwing if it does not fit at the new position.

An `OpenMode` defines how a file is opened: a `ReadOnlyOpenMode` (`READ_ONLY`, or `READ_ONLY_LAZY` before the file
exists, in an existing directory) for mappings for reading, or a `ReadWriteOpenMode` (`READ_WRITE`, `CREATE`,
`OPEN_OR_CREATE`, `RECREATE`) for mutable ones, e.g. `Mappings.dynamicMapping(file, OpenMode.READ_ONLY)` and
`Mappings.dynamicMutableMapping(file, OpenMode.OPEN_OR_CREATE)`; the other kind of open mode does not compile.

`MappingConfig` and `MappingStrategyConfig` configure the file size, rolling files, region size, overlap size, region
caching and async mapping and unmapping; defaults can be set via system properties.

## Quick example
```java
File file = new File("/tmp/fixed.map");

//fixed mutable mapping: maps a fixed slice of the file for writing, here the first 64 bytes
try (MutableMapping mapping = Mappings.fixedMutableMapping(file, OpenMode.OPEN_OR_CREATE, 0, 64)) {
    mapping.buffer().putInt(0, 42);
    mapping.buffer().putInt(60, 43);
}

//fixed mapping for reading only; without length, it spans from the offset to the end of the file
try (Mapping mapping = Mappings.fixedMapping(file, OpenMode.READ_ONLY, 60)) {
    int available = mapping.bytesAvailable();//4
    int value = mapping.buffer().getInt(0);//43
}
```
Dynamic mappings can be moved within a file, mapping regions of the file on demand:
```java
File file = new File("/tmp/data.map");
long mb = 1 << 20;

//DynamicMutableMapping: maps a slice of the file that can be moved, here spanning to the end of the overlap
try (DynamicMutableMapping mapping = Mappings.dynamicMutableMapping(file, OpenMode.OPEN_OR_CREATE)) {
    for (int i = 0; i < 10; i++) {
        mapping.moveTo(i * mb, DynamicMapping.STRETCH_LENGTH);
        mapping.buffer().putInt(0, 100 * i);
        mapping.buffer().putInt(4, 100 * i + 1);
    }
}

//DynamicMapping for reading only; moves keep the length, here 4 bytes for one int after another
try (DynamicMapping mapping = Mappings.dynamicMapping(file, OpenMode.READ_ONLY)) {
    mapping.moveTo(5 * mb, Integer.BYTES);
    int value = mapping.buffer().getInt(0);//500
    mapping.moveBy(Integer.BYTES);
    value = mapping.buffer().getInt(0);//501, length still 4
}

//MappingPool: mappings from the same pool share mapped regions (one pool per thread)
try (MappingPool pool = Mappings.mappingPool(file, OpenMode.READ_ONLY)) {
    DynamicMapping first = pool.acquireMapping();
    DynamicMapping second = pool.acquireMapping();
    first.moveTo(0);
    second.moveTo(4, Integer.BYTES);
    int firstValue = first.buffer().getInt(0);//0
    int secondValue = second.buffer().getInt(0);//1
}
```
Moving a mutable mapping creates the file or extends it as needed, whereas `moveToExisting(..)` moves only to regions
the file already has and returns false otherwise, as a move of a mapping for reading only does: searching a file with
`findLast(..)` or `binarySearchLast(..)` moves this way, so that it never grows the file.

Rolling files with async mapping, i.e. regions mapped ahead in a background thread for sequential access:
```java
//roll file every 1MB, map regions ahead in a background thread when accessed sequentially
int regionSize = 1 << 16;
MappingConfig config = MappingConfig.configure()
        .rollFiles(true)
        .maxFileSize(1 << 20)
        .maxOpenFiles(4)
        .regionSize(regionSize)
        .mappingStrategy(cfg -> cfg.asyncMapping(true));
File file = new File("/tmp/rolling.map");//creates rolling_0.map, rolling_1.map, ...

try (var mapping = Mappings.dynamicMutableMapping(file, OpenMode.OPEN_OR_CREATE, config)) {
    for (int region = 0; region < 64; region++) {
        mapping.moveTo((long) region * regionSize);
        mapping.buffer().putInt(0, region);
    }
}
try (var mapping = Mappings.dynamicMapping(file, OpenMode.READ_ONLY, config)) {
    mapping.moveTo(63L * regionSize);
    int value = mapping.buffer().getInt(0);//63
}
```
The full example is in
[MappingIntroTest](../mmap-mapping/src/test/java/org/tools4j/mmap/mapping/api/MappingIntroTest.java).

Mapping ahead also touches the pages ahead of the mapping's position, so that the thread using them takes no page
faults, see [Touching ahead](#touching-ahead).

## Region overlap
Dynamic mappings map the file in regions of the region size, and every region with an overlap beyond its end: the
region at position `k * regionSize` is mapped with `regionSize + overlapSize` bytes, the overlap being the first bytes
of the next region, mapped a second time. A slice can extend to the end of the overlap, so that at least the overlap
size of contiguous bytes is accessible from any position, also across a region end. `safeLength(alignment)` is the
length that fits at every position that is a multiple of the alignment, the overlap size plus the alignment.

The last region of a file has its overlap too, so that the safe length holds at every position: **files are physically
larger than the max file size by the overlap size.** The max file size is the size of the data a file holds, and the
extra bytes at its end are only accessible through the overlap of its last region. With rolling files, the next file
starts with its own bytes: the tail of a file is not continued in the next one, so data written across the max file
size stays in the file it started in, and is read back through the same region.

Unless set through `MappingConfigurator.overlapSize(..)`, the overlap size is chosen for the file when a mapping is
created (`MappingConfig.OVERLAP_SIZE_AUTO`): 0 on `hugetlbfs`, elsewhere 64 KB or the value of system property
`mmap.mapping.overlapSize`. It is a multiple of the OS page size, at most the region size, and zero for no overlap; on
`hugetlbfs` 0 or a multiple of the huge page size. A configuration with a region smaller than 64 KB must set a smaller
overlap, as creating a mapping fails otherwise.

**A file must be read with an overlap size no larger than the one it was written with.** A region can only be mapped
for reading once the file covers the region plus the reader's overlap, so with a larger overlap, the last region of a
file never becomes available: the writer does not grow the file beyond its own overlap. A smaller overlap is fine, but
limits the contiguous bytes accessible to the reader's overlap. A writable mapping with a larger overlap than a file was
created with grows the file by the difference.

## Huge pages
Mappings use huge pages where the file system provides them, on Linux:
* on `hugetlbfs`, every page is a huge page, typically 2 MB or 1 GB. The region size, the overlap size and the min and
  max file sizes of a writable file must be multiples of the huge page size, which creating the file mapper checks; the
  overlap size is 0 unless set. As `hugetlbfs` cannot write to files, new file space is never written: the file
  initialiser `ZERO` allocates it through `fallocate` (zero fill method `AUTO` or `FALLOCATE`), or extends the file, whose
  new pages the kernel zeroes itself, while `MINUS_ONE` and zero fill method `WRITE` are rejected.
* on `tmpfs` mounted with `huge=always`, the kernel allocates transparent huge pages where it can. Files growing by
  their min file size plus the overlap currently get mostly pages smaller than 2 MB.

Mappings are not advised to use transparent huge pages through `madvise`, so `tmpfs` mounted with `huge=advise`, like
`/dev/shm`, uses small pages.

## Touching ahead
A mapping strategy mapping ahead asynchronously also touches the pages ahead of the mapping's position on its mapping
runtime thread, so that the thread writing or reading them takes no page faults. How far ahead is the touch-ahead mode
(`AsyncMappingConfigurator.touchAheadMode(..)`, or system property `mmap.mapping.touchAhead`):

| Mode | Touches | Chosen by `AUTO` (default) | Why |
|---|---|---|---|
| `ADAPTIVE` | ahead of the position by the distance it moves in a lead time at its rate, 16 KB to 1 MB, at most 32 KB at a time | on disk, and in memory if pages are touched one by one | pages touched far ahead, long before they are written, hold up writeback: near the disk's limit, touching whole regions had tails of milliseconds |
| `REGION` | whole regions as they are mapped ahead; on disk, writable mappings also the rest of the region after each sync | in memory (`tmpfs`, `ramfs`, `hugetlbfs`) if pages are populated through `madvise` | no writeback to hold up; medians the same as adaptively, tails lower on ARM and mixed on x86-64, and simpler |
| `OFF` | nothing | | |

Pages are populated through `madvise` on 64-bit Linux with Java 22 or later and native access, unless the pre-touch
method is `TOUCH` (see below); touching whole regions one page at a time had higher tails than touching adaptively on
ARM, so `AUTO` touches adaptively in memory there.

Ahead means in the direction the position moves, so backward iteration is touched ahead too: adaptively, regions
mapped ahead are touched at the end the position enters them from, their tail when moving backward. A region mapped
again, after its mapping was released, is touched again, as a new mapping faults on every page.

Writable mappings are touched for writing, read-only ones for reading. Pages are populated through `madvise` on Linux
5.14 or later with Java 22 or later, otherwise touched one by one, writing to writable ones and reading read-only ones
(see [Pre-touching](jvm-options.md#pre-touching)); `madvise` is faster and had lower tails on ARM, while on x86-64 in
memory with long messages touching page by page had lower tails (see [Benchmarks](benchmarks.md#touching-ahead)). After
a sync, the operating system write-protects the synced pages, so writing to them faults again: touching whole regions
therefore touches the rest of the region again after each sync of a writable file on disk, while touching adaptively
retouches the pages ahead anyway.

Touching adaptively is tuned by system properties: `mmap.mapping.touchAheadLead` (the lead time, default
`1ms`), `mmap.mapping.touchAheadMin` and `mmap.mapping.touchAheadMax` (the min and max distance in bytes beyond the
position's page, default 16 KB and 1 MB; a min of 0 touches nothing ahead until the rate asks for it) and
`mmap.mapping.touchAheadChunk` (the most touched at a time in bytes, default 32 KB, also for touching after a sync), all
rounded up to whole pages. The distance is the lead time times the position's average rate plus four times its mean
deviation.

The mapping runtime thread backs off when idle (`mmap.mapping.async.mappingRuntimeIdler`) and is not pinned to a CPU
(`mmap.mapping.async.mappingRuntimeCpus`). Let it busy spin or pin it only on isolated cores: on a machine with four
cores, both made the latency tails of the threads using the mappings worse. [Benchmarks](benchmarks.md#touching-ahead)
has the measurements.

## Syncing to disk
Data written to a mapping is in the operating system's page cache: it survives a crash of the JVM, as the operating
system writes it to the file eventually, but not a crash of the operating system or a power loss.
`MutableMapping.sync()` writes the modified pages of the mapping's buffer to the storage device and waits until they
are written, `sync(position, length)` those of a range of file positions, and `sync(position)` those from a position
to the end. Whole pages are written, and syncing takes milliseconds rather than microseconds, so it is no operation
for every write on a latency-critical path.

A fixed mapping syncs a range within the positions it maps. A dynamic mapping syncs any range of the file and stays at
its position: a range within its current region and overlap entirely through its own mapping, any other range region
by region, its current region through its own mapping, other regions through the mappings its caches hold, and else
through temporary mappings, which leave the caches as they are. Nothing is created: syncing ends at the end of the
file, or at a missing rolling file, and continues after the end of an existing rolling file at the start of the next
one. So `sync(0)` syncs the whole file; if earlier rolling files were deleted, it has to start after them.

Syncing uses `msync` on Linux and macOS, and `FlushViewOfFile` followed by `FlushFileBuffers` on Windows. On macOS,
`msync` does not flush the drive's write cache, so recently synced data may still be lost on a power loss.

## Monitoring
`Mappings.mappedBytes()` and `Mappings.mappingCount()` return the bytes and the number of memory mappings the library
currently has mapped in the JVM, for all mappings and pools, and for queues built on them. This includes regions that
are cached, mapped ahead or waiting to be unmapped by a background thread, and returns to its previous value once they
are closed. It is the virtual address space taken, not memory use: pages never accessed take no memory, and a region
mapped several times counts each time. The count matters against the operating system's limit of mappings per
process, e.g. `vm.max_map_count` on Linux (65530 by default, also counting the JVM's own mappings), which many
readers with large caches and map-ahead can approach.

## Concurrent Access
Mappings and mapping pools are not thread-safe: each thread needs its own mappings, or its own pool. The mapped
memory itself is shared, however, and the mapping's buffer supports CAS and memory ordering operations, for
`long` and `int` values:
* CAS: `compareAndSetLong`, `getAndAddLong`, ...
* Memory ordering: `putLongRelease`, `getLongAcquire`, `putLongVolatile`, `getLongVolatile`, ...

Atomic operations require naturally aligned file positions, e.g. a multiple of 8 for `long` values. Threads, and also
processes, can hence coordinate through their own mappings of the same file, as the queue does when appenders claim
the next entry.

## Closing
Closing a mapping with async mapping or unmapping stops its task on the background thread: the task finishes its
pending work, for instance the regions still to unmap, during the first four fifths of the close timeout, and is then
stopped; a timeout is reported to the error listener. The close timeouts are 5 seconds by default
(`AsyncMappingConfigurator.closeTimeout(..)` and `AsyncUnmappingConfigurator.closeTimeout(..)`, or the system
properties `mmap.mapping.async.mappingCloseTimeout` and `mmap.mapping.async.unmappingCloseTimeout`).
