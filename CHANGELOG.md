# Changelog

Notable changes per release. Entries are curated from the commits since the previous release tag; run
`./gradlew -q changelogDraft` for a draft of the next release's entry.

## 3.0 (unreleased)

### Breaking changes
- `RegionMapping`, `ElasticMapping` and `AdaptiveMapping` are merged into `DynamicMapping`, which maps a slice of the
  file of any length up to the end of the region its position lies in. Moves without a length map the length last
  requested: `DynamicMapping.STRETCH_LENGTH`, the default, stretches to the region end at every move, as the former
  elastic mapping did, and an explicit length maps exactly that length, throwing `IllegalArgumentException` if it does
  not fit at the new position, where the former adaptive mapping shortened it. `Mappings.dynamicMapping(..)` replaces
  `regionMapping(..)`, `elasticMapping(..)` and `adaptiveMapping(..)`, and `MappingPool.acquireMapping()` the three
  acquire methods. The region methods are gone (`regionOffset()`, `regionStartPosition()`, `positionStepSize()`,
  `moveToRegion(..)` and the moves to the first, next, previous or current region): move to the position instead, with
  the region arithmetic of `regionMetrics()` if needed. `DynamicMapping` and `MappingPool` no longer extend
  `RegionAware`: the region size is `regionMetrics().regionSize()`. `maxLength()` is renamed to
  `maxLengthAtCurrentPosition()`.
- Mappings for reading only and mutable mappings are separate types: `Mapping`, `FixedMapping`, `DynamicMapping` and
  `MappingPool` are for reading only, `Mapping.buffer()` returning a `MemoryBuffer`, and the new `MutableMapping`,
  `FixedMutableMapping`, `DynamicMutableMapping` and `MutableMappingPool` extend them for writing, `buffer()` returning
  a `MutableMemoryBuffer`. `Mappings.fixedMutableMapping(..)`, `dynamicMutableMapping(..)` and `mutableMappingPool(..)`
  create the mutable ones. The `@Unsafe` factories taking a `FileMapper` or `RegionMapper` are removed from `Mappings`.
  `OpenMode` is now a sealed interface over the new enums `ReadOnlyOpenMode` (`READ_ONLY`, `READ_ONLY_LAZY`) and
  `ReadWriteOpenMode` (`READ_WRITE`, `CREATE`, `OPEN_OR_CREATE`, `RECREATE`), whose constants it also defines, so that
  `OpenMode.READ_ONLY` and the others still work; the mapping factories take the enum of their kind, so that a mutable
  mapping of a file opened for reading only, or the reverse, does not compile. `Queue.open(..)` still takes any
  `OpenMode`. As `OpenMode` is no longer an enum, `OpenMode.values()` and `valueOf(..)` are gone, and switches need the
  enum types.
- Dynamic mappings map every region together with the next one, so that a whole region of contiguous bytes is
  accessible from any position, also across a region end: `MappingConfig.overlap()`, true by default, set with
  `MappingConfigurator.overlap(..)` or system property `mmap.mapping.overlap`. The max length at a position and
  `DynamicMapping.STRETCH_LENGTH` extend to the end of the next region, and the new
  `DynamicMapping.safeLength(alignment)` is the length that fits at every aligned position, the region size plus the
  alignment. A mapping never extends beyond its file, so files keep their size, and the last region of a file is
  mapped alone, where the safe length does not hold. A read-only mapping of a region is available once the file covers
  the next region as well, unless it is the last region of the file. `overlap(false)` restores the previous behaviour.
  `RegionMetrics` has the new `overlapSize()`, `mappingSize(..)`, `maxLengthAtPosition(..)` and `safeLength(..)`,
  and no longer extends `RegionAware`, which is removed; the `@Unsafe` `RegionMappers` factories take `RegionMetrics`
  instead of a region size.
- Creating rolling files ahead is removed, as mapping ahead and mapping the last region of a file already create the
  next file: `MappingConfig.filesToCreateAhead()`, `AppenderConfig.headerFilesToCreateAhead()` and
  `payloadFilesToCreateAhead()`, their configurator methods, also in `QueueConfigurator`, and the system properties
  `mmap.mapping.filesToCreateAhead`, `mmap.queue.appenderHeaderFilesToCreateAhead` and
  `mmap.queue.appenderPayloadFilesToCreateAhead`; the `@Unsafe` rolling file mapper factories no longer take it.
- Queues map every payload region together with the next one if the payload overlap size stored in the queue layout
  is positive, `QueueLayoutConfig.payloadOverlapSize()`: unless set through `QueueConfigurator.payloadOverlapSize(..)`
  (`QueueLayoutConfig.PAYLOAD_OVERLAP_SIZE_AUTO`), chosen when the queue is created, 0 on `hugetlbfs`, elsewhere 64 KB
  or the value of system property `mmap.queue.payloadOverlapSize`; a non-negative multiple of 4096 up to the payload
  region size, on `hugetlbfs` 0 or a multiple of the huge page size, checked whenever a queue is opened, also with an
  existing queue. An entry up to the new `QueueLayoutConfig.safeEntryLength()`, equal to the payload overlap size, fits
  at every position, also across a region end; entries never cross the end of a payload file, so in the last region of
  a file, an entry that does not fit starts in the next file. The new `Appender.appending()` has this capacity by
  default, or 1 KB without overlap, and the new `AppenderConfig.appendingCapacity()` (system property
  `mmap.queue.appenderAppendingCapacity`) sets it. `Appender.appending(capacity)` and the `append(..)` methods accept
  entries up to the new `QueueLayoutConfig.maxEntryLength()`, the payload region size plus the payload overlap size
  minus 8 bytes (was the payload region size minus 4 bytes), starting a longer entry at the next payload region if it
  does not fit at the next position. **`AppendingContext.ensureCapacity(..)` is removed**: use `appending()`, or
  `appending(capacity)` with the capacity needed. The new `Queue.layout()` returns the layout stored with the queue.
  The queue format version is 3: queues created with earlier versions can't be opened.
- Mappings and queues expose mmap-core's memory buffers instead of Agrona's: `MutableMapping.buffer()` and
  `AppendingContext.buffer()` return a `MutableMemoryBuffer`, `Mapping.buffer()`, `Entry.buffer()` and the buffer
  passed to `EntryHandler.onEntry(..)` are `MemoryBuffer`s, and `Appender.append(MemoryBuffer, int, int)` replaces
  `append(DirectBuffer, int, int)`. The buffers of read-only mappings are read-only: writes throw
  `ReadOnlyBufferException` instead of failing in the JVM. The buffers are little endian, the native byte order that
  Agrona's used on the usual platforms, so the file format is unchanged there.
- The basic types `Closeable`, `Describable`, `ErrorListener` and `LifecycleListener` moved from
  `org.tools4j.mmap.mapping.api` to `org.tools4j.mmap.core.base`, the `@Unsafe` annotation to
  `org.tools4j.mmap.core.unsafe`, and `LoggingErrorListener` from `org.tools4j.mmap.mapping.impl` to
  `org.tools4j.mmap.core.logging`, in the new module `mmap-core`, which `mmap-mapping` depends on.
- The default error listener is configured for all modules with the system property `mmap.core.errorListener`
  (`LOGGING`, the default, `NO_OP` or a class name), replacing `mmap.mapping.errorListener`; `ERROR_LISTENER_PROPERTY`,
  `ERROR_LISTENER_DEFAULT`, `LOGGING_LISTENER` and `defaultErrorListener()` moved from `MappingConfigurations` to
  `org.tools4j.mmap.core.config.CoreConfigurations`. `LoggingLifecycleListener` moved from
  `org.tools4j.mmap.mapping.impl` to `org.tools4j.mmap.core.logging` and logs all resources at its level; the
  `LOG_INFO` and `LOG_WARN` values of `mmap.mapping.lifecycleListener` still log internal resources at debug level,
  combining two logging listeners with the new `LifecycleListener.conditional(condition, matching, other)`.
- CPU pinning moved from `org.tools4j.mmap.mapping.api` to `org.tools4j.mmap.core.pinning` in `mmap-core`:
  `CpuPinning` and `CpuBinding`, and from `org.tools4j.mmap.mapping.impl` the public `CpuLists` and `SystemCpus`;
  `PinnedThreadFactory` and `PinnedCpuBinding` are no longer public, as `CpuPinning.threadFactory(..)` and
  `pinCurrentThread(..)` create them.
- Mapping and unmapping file regions by address moved from `FileChannels` in `org.tools4j.mmap.mapping.unsafe` to
  `FileMappings` in `org.tools4j.mmap.core.unsafe` in `mmap-core`.
- Async runtimes wait with mmap-core's `Idler` (`org.tools4j.mmap.core.idle`) instead of Agrona's `IdleStrategy`:
  `AsyncRuntime.create(..)`, `AsyncRuntimeInstances.newMappingRuntime(..)` and `newUnmappingRuntime(..)`, and the
  configurators' `mappingRuntimeUsing(..)` and `unmappingRuntimeUsing(..)` take an `Idler`, e.g. `Idler.backoff()`,
  `Idler.backoff(maxSpins, maxYields, minParkNanos, maxParkNanos)` or `IdleMode.BUSY_SPIN.idler()`. Idlers keep no
  state: `int idle(int idleCount)` gets the number of idles since the last work and returns it incremented, so that
  one idler serves all threads, and the configurators no longer take a `Supplier` of idlers. The system properties
  `mmap.mapping.async.mappingRuntimeIdleStrategy` and `mmap.mapping.async.unmappingRuntimeIdleStrategy` are renamed
  to `mmap.mapping.async.mappingRuntimeIdler` and `mmap.mapping.async.unmappingRuntimeIdler`, accepting `NO_OP`,
  `BUSY_SPIN`, `YIELDING` or `BACKOFF` (the default) besides the class name of an idler, instantiated once per
  property value, and `MappingConfigurations.default(Un)mappingRuntimeIdleStrategySupplier()` is replaced by
  `default(Un)mappingRuntimeIdler()`.
- The mapping strategy `MappingStrategy.AsyncMapAheadStrategy` is renamed to `AsyncMappingStrategy`, also as the
  value of the `mmap.queue.*MappingStrategy` system properties, and `MappingStrategyConfig.getDefaultAsyncMapAhead()`
  to `getDefaultAsync()`, like the sync strategies.
- Agrona is no longer a dependency of `mmap-mapping` and `mmap-queue`: applications using Agrona themselves need
  their own dependency on it. It remains an optional dependency of `mmap-core` for CPU pinning on Java 17 to 21.
- The `@Unsafe` `FileMapper.map(..)`, `RegionMapper.map(..)` and `RegionMapper.mapInternal(..)` take a `MappingMode`
  (replacing the pre-touch flag, as touching pages is up to the async region mapper now; `RegionMapper.map(position)`
  has no overload without it): `MAP_OR_CREATE` creates or extends the file as needed, and the new `MAP_IF_EXISTS` maps
  only what exists, returning `NULL_ADDRESS` instead of creating or extending the file; read-only mappers ignore it.
- Queues that sync, the default on a disk, are recovered after a crash (see Added): with the default recovery mode
  `MANUAL`, **opening a queue for writing after a crash fails with `RecoveryRequiredException`** if invalid entries
  would have to be removed, until the queue is repaired with `QueueAdmin` or `mmap-admin`, or opened with an automatic
  recovery mode; readers opened meanwhile wait for the recovery.
- `Poller.poll(..)` returns the new `Poller.PENDING_RECOVERY` (-4) while the queue awaits recovery, and
  `HANDLER_ERROR`, `UNKNOWN_ERROR` and `CLOSED` move from -4, -5 and -6 to -5, -6 and -7: recompile code using them,
  as the compiler inlines the constants.
- **File locking and the names of queue files changed: processes of 2.x and 3.0 must never use the same files at the
  same time**, as neither sees the locks of the other.
  - Data files are never locked any more, as on Linux and macOS, closing any descriptor of a file releases all locks
    of the process on it, also one held through another descriptor. Read-write file mappers lock an empty lock file
    next to the data file instead, while they create, initialise or extend it: named like it, with its ending replaced
    by `.lck`, or `.lck` appended if it has none, for instance `data.lck` for `data.map`; the files of a stream of
    rolling files share the lock file of their base file. A fixed mapping opened with `OpenMode.READ_WRITE` of a file
    long enough already creates none, as it never extends the file. Lock files are only ever locked, never read or
    written, and stay next to the data files.
  - The queue files are renamed: `<name>_meta.mmq`, `<name>_head.mmq` and `<name>_data_<id>.mmq` (were `_met`,
    `_hdr` and `_dat_<id>`), next to the new sync file `<name>_sync.mmq`. The appender IDs (were in `_ids`) are kept
    in the meta file, after the layout, which is written through a mapping, is 128 bytes long (or longer, the bytes
    beyond ignored) and has a CRC-32C of its layout, so that a corrupt meta file is rejected. A queue is locked
    through lock files created with it: the open lock `<name>_open.lck`, held while opening, closing and creating the
    queue (it replaces the lock on the meta file), the writer lock `<name>_writ.lck`, held by every queue instance
    open for writing, and the reader lock `<name>_read.lck`, besides one lock file per growing file stream, for
    instance `<name>_head.lck`; see [Locks](docs/crash-recovery.md#locks).
  - Queues of earlier versions can't be opened anyway, as the queue format version is 3.

### Added
- Memory buffers in `mmap-core` (`org.tools4j.mmap.core.buffer`, entry point `MemoryBuffers`), to replace Agrona's
  buffers: flyweights wrapping direct memory, byte buffers and arrays, and buffers of fixed or expandable capacity,
  also over an existing `byte[]`, `long[]` or `ByteBuffer` (`MemoryBuffers.wrap(..)`), little endian and bounds
  checked, with ordered and atomic access on direct memory and `long[]`-backed heap memory. `MemoryBuffers.slice(..)`
  shares a range of another buffer's memory, read-only if that buffer is, `readOnly(..)` returns a read-only view of
  a buffer or a range that cannot be written through, not even after a cast, and `copyOf(..)` a writable copy in the
  same kind of memory, heap or direct, with ordered access. `byteArray()`, `longArray()` and `byteBuffer()` return the
  array or byte buffer holding a buffer's memory, `wrapOffset()` the offset of index 0 in it, to pass it to APIs
  taking arrays or byte buffers. Memory is accessed through `jdk.internal.misc.Unsafe`, or with
  `-Dmmap.core.memoryAccess=FFM` through the Foreign Function and Memory API on Java 22 or later; the alignment check
  of ordered accesses can be disabled with `-Dmmap.core.alignmentCheck=false`.
- Mirrored buffers, `MemoryBuffers.mirrored(size, copies)`: memory mapped the given number of times one after the
  other, so that an access running over the end of a copy continues at the start of the memory, for instance for a
  ring buffer whose entries never need to be split at its end (a magic or double-mapped ring buffer). Fixed direct
  buffers with ordered access and atomics, unmapped once no buffer references the memory any more; on Java 22 or later
  through the Foreign Function and Memory API, on 64-bit Linux, macOS and Windows, with
  `--enable-native-access=ALL-UNNAMED` to avoid a warning by the JVM. `MemoryBuffers.mirroringSupported()` tells
  whether they are supported, `mirrorGranularity()` gives the granularity of their size.
- CPU pinning no longer needs Agrona and supports Linux on all architectures: the CPU affinity is set through the
  Foreign Function and Memory API on Java 22 or later, otherwise through Agrona if on the class path (now an optional
  dependency of `mmap-core`), otherwise through the `taskset` command; the system property `mmap.core.threadAffinity`
  (`AUTO`, the default, `FFM`, `AGRONA`, `TASKSET` or `NONE`) chooses one, and `CpuPinning.mode()` returns the one in
  use. Pinning through FFM or Agrona needs `--enable-native-access=ALL-UNNAMED` to avoid a warning by the JVM, for FFM
  since Java 22 and for Agrona since Java 24. `CpuPinning.currentThreadAffinity()` returns the CPUs the calling thread
  may run on.
- The file initialiser `ZERO` allocates new file space with `fallocate` on 64-bit Linux with Java 22 or later instead
  of writing zeros, holding the file lock for microseconds rather than about a millisecond per 2 MB and writing no
  zeros to disk before the data; it needs native access, enabled with `--enable-native-access=ALL-UNNAMED`. The system
  property `mmap.mapping.zeroFill` selects the method: `AUTO` (the default, allocating if native access is enabled),
  `FALLOCATE` (allocating whenever the JVM allows it, warning when writing zeros instead) or `WRITE` (always writing
  zeros), see [Zero fill](docs/jvm-options.md#zero-fill). A file system without `fallocate` is detected once per file.
- **Touching ahead:** with async mapping, the mapping thread touches the pages ahead of each mapping's position, so that
  appenders and readers hardly take page faults, also moving backward, e.g. iterating backward. `TouchAheadMode`
  `ADAPTIVE` (a distance ahead following the rate the position moves at), `REGION` (every region mapped ahead whole),
  `OFF`, or `AUTO` (the default: `REGION` on a file system in memory if pages are populated through `madvise`, else
  `ADAPTIVE`), set with `AsyncMappingConfigurator.touchAheadMode(..)` or `mmap.mapping.touchAhead`; adaptive touching is
  tuned with `mmap.mapping.touchAheadLead`, `touchAheadMin`, `touchAheadMax` and `touchAheadChunk`; both touch
  `touchAheadOverlap` bytes (64 KB) of the next region mapped with a region. Writable files on
  disk are touched again after a sync, which write-protects the synced pages. See [Touching
  ahead](docs/mappings.md#touching-ahead).
- Pages are touched with one `madvise` call on 64-bit Linux 5.14 or later with Java 22 or later instead of touching
  every page: `MADV_POPULATE_WRITE` for writable mappings, about three times as fast on a disk, and
  `MADV_POPULATE_READ` for read-only ones, which were not touched before; it needs native access, enabled with
  `--enable-native-access=ALL-UNNAMED`. The system property `mmap.mapping.preTouch` selects the method: `AUTO` (the
  default, through `madvise` if native access is enabled), `MADVISE` (whenever the JVM allows it, warning when
  touching instead) or `TOUCH` (always touching), see [Pre-touching](docs/jvm-options.md#pre-touching).
- Writable files and queues on `hugetlbfs`, mapped with huge pages: region and file sizes and a queue's payload
  overlap size must be multiples of the huge page size, new file space is allocated through `fallocate` or by
  extending the file, never written (`MINUS_ONE` and zero fill method `WRITE` are rejected there), and queues there
  don't sync (sync mode `ON` is rejected) and have a meta file of one huge page; a queue's stored layout is checked
  when it is opened, see
  [Huge pages](docs/mappings.md#huge-pages) and [Huge pages](docs/queues.md#huge-pages) of queues.
- `ErrorLogThrottle` (`org.tools4j.mmap.core.logging`), which the logging error listener uses to suppress
  repetitions of recent errors, is public, so that own error listeners can throttle alike, with the repeat interval
  and the clock measuring it (`NanoClock` in `org.tools4j.mmap.core.base`) as options.
- `DynamicMapping.moveToExisting(position)` and `moveToExisting(position, length)` move only to regions the file
  already has, returning false instead of creating the file or extending it, for instance to search a file without
  growing it.
- `Mappings.mappedBytes()` and `Mappings.mappingCount()` return the bytes and the number of memory mappings
  currently mapped by the library in the JVM, for monitoring the address space it takes, the number of mappings
  against limits such as Linux's `vm.max_map_count`, or that closing releases all mappings.
- Queues can log lifecycle events differently from the mapping module, with the system property
  `mmap.queue.lifecycleListener`, accepting the values of `mmap.mapping.lifecycleListener`, whose value it uses if not
  set.
- `Queue.close()` warns through the error listener of each appender, poller and reader still open that another thread
  created, before closing any of them: that thread should have closed it, and closing one still in use can crash the
  JVM, which the warning then precedes.
- **Durability:** queues sync their entries to disk, so that they survive a crash of the machine, see
  [Durability](docs/queues.md#durability). Whether a queue syncs is part of its layout: `SyncMode` `ON`, `OFF` or `AUTO`
  (the default, off only on a file system in memory such as tmpfs; `SyncMode.resolve(directory)` tells how it resolves),
  set with `QueueConfigurator.syncMode(..)` or `mmap.queue.syncMode`. `Queue.durability()` returns the queue's
  `Durability`: `durableIndex()`, `syncState()` (`OFF`, `OK`, `ABORTED` or `FAILED`), `requestSync(index)` and
  `sync(index, maxWait, unit)`; a syncer syncs the entries of all appenders of all processes in rounds, on request and
  at an interval, 1 ms by default (0 syncs on request only); the pages appenders are still writing are synced less
  often, every 10 ms by default, as syncing write-protects them. `Appender.requestSync()`, `sync(maxWait, unit)`,
  `isSynced()` and `lastAppendedIndex()` sync the entries appended through an appender; closing an appender requests
  them, and closing the queue syncs the requested entries, waiting up to a close timeout. Appenders and readers
  implement `DurabilityStatus`. Configured with `QueueConfigurator.durabilityConfig(..)`: the sync interval, the syncer
  runtime and its idler, the close timeout, and the thresholds of the warnings that syncing falls behind, lags behind
  (`maxSyncLag`, default 1 s) or stalls in a round (`maxSyncRoundTime`, default 200 ms); system properties
  `mmap.queue.syncInterval`, `mmap.queue.activeWindowSyncInterval`, `mmap.queue.activeWindowSize`,
  `mmap.queue.syncerRuntimeIdler`, `mmap.queue.syncerRuntimeSharingPolicy`, `mmap.queue.syncCloseTimeout`,
  `mmap.queue.maxSyncLag` and `mmap.queue.maxSyncRoundTime`.
- Readers of durable entries only: `ReaderConfigurator.durableOnly(true)`, or `mmap.queue.pollerDurableOnly`,
  `mmap.queue.entryReaderDurableOnly` and `mmap.queue.entryIteratorDurableOnly`, make a poller, entry reader or entry
  iterator read the entries up to the durable index only. `IndexReader.durableOnly()` and `lastCommittedIndex()`, the
  last entry appended, durable or not, next to `lastIndex()`, the last one the reader can read.
- **Checksums:** appenders store a CRC-32C with each entry, of its length and data, bound to its index;
  `EntryHeader.storedChecksum()` and `computeChecksum()` differ if an entry is corrupt. Part of the queue layout:
  `ChecksumMode` `ON`, `OFF` or `AUTO` (the default, following the sync mode), set with
  `QueueConfigurator.checksumMode(..)` or `mmap.queue.checksums`. `Checksums` in `mmap-core` computes CRC-32 and
  CRC-32C over a range of a `MemoryBuffer` without allocating.
- **Crash recovery:** a queue that syncs is recovered after a crash, see [Crash recovery](docs/crash-recovery.md). The
  first writer to open after a writer crashed validates the entries after the durable index, an entry being invalid if
  its header is missing before a later one (a gap), its payload is missing, its length invalid or its checksum fails,
  and acts as the `RecoveryMode` defines: `AUTO_TRUNCATE_AT_FIRST_INVALID`, `AUTO_TRUNCATE_TO_DURABLE`, or `MANUAL`
  (the default), which throws `RecoveryRequiredException` instead of removing entries; set with
  `DurabilityConfigurator.recoveryMode(..)` or `mmap.queue.recoveryMode`. Readers of a queue awaiting recovery wait
  for it, allocating nothing: pollers return `Poller.PENDING_RECOVERY`, and `syncState()` returns the new
  `SyncState.RECOVERY_PENDING`; without write access to the lock files, a reader checks the entries itself. A copy of
  a queue is recovered as a queue without durable entries, as it is not known to be on disk; it is recognised by the
  inode number of the sync file and, on Linux with Java 22 or later and native access enabled, its birth time, as
  Linux reuses the inode numbers of deleted files, for instance of a queue a backup is restored over. After a failed
  sync, the queue cannot be opened for writing until it is repaired. Recoveries are reported as warnings.
- Queues on network file systems: opening one warns, as memory-mapped files are not coherent across hosts; a writer
  refuses to join a writer that started on another host, or on this host before it rebooted, through the boot ID
  stored with each term; lock timeouts name a stale lock of a crashed host as a cause, with the advice to break the
  locks.
- `QueueAdmin` (package `org.tools4j.mmap.queue.admin`) and its command line tool `mmap-admin` (published as
  `mmap-queue-<version>-admin.zip`), maintaining an existing queue: layout and size, validating, enabling and disabling
  checksums, copying (`copyTo(..)`, also with another layout and a filter removing entries), compacting, deleting
  entries, truncating, deleting unused files and releasing the appender IDs of crashed processes; see
  [Queue admin](docs/queues.md#queue-admin). For crash recovery, `status()` returns a `QueueStatus`, with whether a
  writer is alive, the terms, the durable index and the findings after it with the entries each repair strategy would
  remove, and `inspect(..)` passes every entry with its finding, both reading the queue without opening it;
  `repair(RepairStrategy)` (`TRUNCATE_AT_FIRST_INVALID`, `REMOVE_INVALID` or `TRUNCATE_TO_DURABLE`) and
  `repair(RepairDecider)`, deciding per entry, repair a queue, completed by the next admin operation if interrupted;
  `breakLocks()` breaks the stale locks of a crashed host on a network file system. The tool has the commands `info`,
  `dump`, `repair`, with `--dry-run` and `--interactive`, and `break-locks`.
- `MutableMapping.sync()`, `sync(position)` and `sync(position, length)` write the modified pages of a mapping to disk
  and wait until they are written: `msync` on Linux and macOS, `FlushViewOfFile` and `FlushFileBuffers` on Windows.
- Close timeouts for async mapping and unmapping: closing finishes the pending work of the background task during the
  first four fifths of the timeout, then stops it, reporting a timeout to the error listener; 5 s by default,
  `AsyncMappingConfigurator.closeTimeout(..)` and `AsyncUnmappingConfigurator.closeTimeout(..)`, or
  `mmap.mapping.async.mappingCloseTimeout` and `mmap.mapping.async.unmappingCloseTimeout`.
- `mmap-perf` options for the mmap queue: `--checksums`, `--sync`, `--sync-interval`, `--sync-request <n>` (senders
  request a sync after every n messages), `--durable-only` (receivers read durable messages only, so that the latency
  includes syncing), `--syncer-idler` and `--touch-ahead`; the script `mmap-perf-sync` in its distribution runs a matrix
  of durable message latencies, see [Benchmarks](docs/benchmarks.md#durability).

### Changed
- The only JVM option needed is `--add-exports java.base/jdk.internal.misc=ALL-UNNAMED` (or `--add-opens`):
  `--add-opens java.base/sun.nio.ch=ALL-UNNAMED` is no longer needed, as the JDK internals for mapping files are now
  reached through the JDK's trusted lookup.
- Mappings move to another region faster when several mapping strategies are in use, about 12 instead of 32 ns per
  region crossing with three region mapper types: the region mappers declare all methods themselves rather than
  sharing default methods, as the new annotation `@OverrideAll` (`org.tools4j.mmap.core.base`) on `RegionMapper` asks
  of all its implementations.
- File locks allocate nothing any more, and closing a mapping no longer releases a lock that another mapping of the
  same file in the JVM holds at the time, as the handles of a lock file in the JVM share its channels.
- `AppendingContext.commit(length)` with an invalid length throws without closing the context, so that the entry can
  still be committed with a valid length or aborted; it used to abort the entry.
- Regions mapped ahead on a disk are no longer touched whole when mapped, which dirtied pages long before they were
  written and held up writeback near the disk's limit: touching ahead (see Added) touches adaptively there by default.
  Mapping ahead no longer touches pages itself, only touching ahead does.
- An appender that fell behind other appenders catches up with a galloping search for the end of the queue, reading
  about 2·log2(n) headers for n entries appended meanwhile instead of all n.

### Fixed
- Creating an appender no longer creates or extends header files: its search for the end of the queue probed up to
  the next power of two of the last index, creating rolled header files or extending a non-rolling one up to there.
- `DynamicMapping.findLast(..)` and `binarySearchLast(..)` no longer create or extend files: probing beyond the last
  match of a mutable mapping extended the file or created rolling files, and threw beyond the max file size of a
  non-rolling file.
- Closing an appender aborts its open appending context, whose buffer then has zero capacity and whose commit throws
  `IllegalStateException`; the buffer used to stay wrapped around the unmapped payload, so that accessing it could
  crash the JVM, and a commit threw `IndexOutOfBoundsException`. An aborted context's buffer has zero capacity too,
  as documented.
- A queue meta file without magic number that is longer than a meta file is rejected as foreign instead of being
  treated as an incomplete meta file and overwritten, and a meta file longer than its format defines is rejected.

## 2.1 (2026-11-14)

### Breaking changes
- Pollers and entry iterators no longer idle while the queue or its first entry does not exist yet; idling is left to
  the application's poll or iteration loop. Removed `ReaderConfigurator.pendingIdleStrategy(..)`,
  `pendingQueueIdleStrategy(..)` and `pendingDataIdleStrategy(..)`, the corresponding `ReaderConfig` getters, and the
  system properties `mmap.queue.pendingQueueIdleStrategy`, `mmap.queue.pollerPendingDataIdleStrategy` and
  `mmap.queue.entryIteratorPendingDataIdleStrategy`.
- File initialisers are reworked: `FileInitialiser.none()` and `minLength(..)` are replaced by the initialisers
  `FileInitialiser.LAZY` (sparse file space, the default), `ZERO` and `MINUS_ONE` (allocating new space by writing
  zero or minus one bytes, so that writing to the mapping cannot fault on a full disk). A custom initialiser returns a
  `PreAccessHook` per access mode, invoked when a file is opened (`onOpen`) and extended (`onExtend`); mappers ensure
  the min file length themselves. Fixed mappings allocate their writable files with zero bytes.
- The file initialiser is part of `MappingConfig` (`MappingConfigurator.fileInitialiser(..)`, system property
  `mmap.mapping.fileInitialiser` with `LAZY`, `ZERO`, `MINUS_ONE` or a class name). The `Mappings` overloads taking a
  `FileInitialiser` are removed, and `FileMappers.create(..)` takes the initialiser from the config.

### Added
- Appenders can prefill new space of header and payload files, reserving the disk space so that appending cannot
  fault on a full disk: `AppenderConfigurator.prefillFiles(..)`, `prefillHeaderFiles(..)` and `prefillPayloadFiles(..)`,
  or the system properties `mmap.queue.appenderPrefillHeaderFiles` and `mmap.queue.appenderPrefillPayloadFiles`
  (default: sparse files, as before).

### Changed
- The default region size is 2 MB instead of 64 KB, for huge page eligibility and fewer unmaps; existing queues keep
  theirs. The maximum entry size of new queues with default region sizes grows accordingly.
- Regions are pre-touched only when mapped ahead by the async mapping thread, so that appenders with sync mapping
  strategies no longer stall at region boundaries, and pre-touching faults in every page, also on Windows and aarch64.
- New appenders find the end of the queue with a binary search, and scan back for their own last entry only if their
  appender ID has a payload file: opening an appender on a long queue takes well under a millisecond instead of
  seconds when the ID has no entries or its last entry is near the end.
- Readers look up payload mappings by appender ID in an array instead of a hash map, which makes polling about 15%
  faster per entry.
- Open modes determine whether rolling files exist by the first rolling file alone, without scanning the directory;
  rolling files whose first file was deleted are not supported.
- New queues expand their header files and roll them at 1 GB instead of creating 64 MB files at full size, so that
  header files roll about as rarely as payload files; existing queues keep their layout.
- Appenders create the next rolling header and payload file ahead, and rolling files keep up to 4 files open instead
  of 3 to make room for it.
- Async mapping maps 4 regions ahead instead of 2, with region caches of 8 instead of 4 regions, so that mapping
  ahead stays ahead of fast appenders; the cache sizes keep the previous payload region mapped for entries growing
  across a region.
- The mapping runtime thread backs off when idle instead of busy spinning, so that it no longer occupies a CPU by
  default; set `mmap.mapping.async.mappingRuntimeIdleStrategy` to `org.agrona.concurrent.BusySpinIdleStrategy` for
  the previous behaviour.
- Class files are compiled for Java 17 whatever JDK builds them, so that a release built on a newer JDK runs on
  Java 17 (checked by a CI job building on Java 25 and testing on Java 17).
- The benchmark `mmap-perf` prints its usage when run without options, instead of starting a run with the defaults;
  pass for instance `--queue mmap` to run it with the defaults.

### Fixed
- Files are extended under an exclusive file lock, so that a process extending a file with an outdated length can no
  longer truncate it after another process extended it further.
- Sync mapping strategies over rolling files allocating garbage on every region mapped.
- Closing appenders and readers with async mapping took tens of milliseconds, waiting for the async mapping thread
  in steps of 20 ms; it now takes about a millisecond.
- Waiting for a file lock held by another thread or process retried only every 10 ms; it now retries every
  millisecond, for instance when several appenders extend the same file.

### Dependencies
- Agrona 2.7.1 (was 2.7.0).
- Chronicle Queue 2026.8 in `mmap-perf` (was 5.21.98), which also runs on Java 21 and 25.

## 2.0 (2026-11-02)

2.0 is not compatible with 1.0: neither the API nor the queue files. Queues written by 1.0 cannot be opened by 2.0,
and there is no migration, since 1.0 is considered a draft release that is not publicly used yet.

### Breaking changes
- Module `mmap-region` renamed to `mmap-mapping`, packages `org.tools4j.mmap.region.*` to `org.tools4j.mmap.mapping.*`.
- New queue file format: a meta file (`<name>_met.mmq`) stores the queue layout (region and file sizes, expand and
  roll flags), which applies to everyone opening the queue later.
- The method `Queue.create(..)` was renamed to `Queue.open(..)`. Mappings and queues are opened with an `OpenMode`
  (`READ_ONLY`, `READ_ONLY_LAZY`, `READ_WRITE`, `CREATE`, `OPEN_OR_CREATE`, `RECREATE`) instead of an `AccessMode`.
- Region size moved from `MappingStrategyConfig` to `MappingConfig`. Queues have one header and one payload region
  size (`mmap.queue.headerRegionSize`, `mmap.queue.payloadRegionSize`) instead of one per accessor kind.
- No logging in the library: lifecycle events go to a `LifecycleListener` and swallowed errors and warnings to an
  `ErrorListener`, both configured in `MappingConfig` and `QueueConfig`. The defaults log to SLF4J if present, else
  to java.util.logging; SLF4J is an optional dependency.
- Mapping errors are thrown instead of being logged; `NULL_ADDRESS` now only means "not available yet".
- System properties `mmap.mapping.async.mappingRuntime` and `mmap.mapping.async.unmappingRuntime` removed; custom
  runtimes are set through the async mapping and unmapping configurators.
- The method `AsyncMappingConfigurator.mappingRuntimeUsing(..)` takes either an idle strategy or a thread factory;
  set both by chaining.
- Entry iterators end once `hasNext()` returns false, like Java collection iterators; use `IterableContext.continuous()`
  for iterators returning entries appended later. `IterableContext.reverse()` (a toggle) is replaced by `backward()`.

### Added
- Iteration modes `FORWARD` (default), `BACKWARD` and `CONTINUOUS`, set with `IterableContext.forward()`,
  `backward()` and `continuous()`, and queried with `mode()`.
- CPU pinning (Linux x86_64 and aarch64): `CpuPinning.pinCurrentThread(..)` and `CpuPinning.threadFactory(..)`;
  mapping runtime threads are pinned with `mmap.mapping.async.mappingRuntimeCpus`, e.g. `4-7`. Async runtimes accept
  a `ThreadFactory`.
- The open mode `READ_ONLY_LAZY` for readers of queues that do not exist yet.
- Pollers and entry iterators idle instead of busy spinning while there is nothing to read yet: until the queue
  exists (`READ_ONLY_LAZY`), and until its first entry. Both default to a `BackoffIdleStrategy`, set per reader with
  `ReaderConfigurator.pendingQueueIdleStrategy(..)` and `pendingDataIdleStrategy(..)`, or with
  `mmap.queue.pendingQueueIdleStrategy`, `mmap.queue.pollerPendingDataIdleStrategy` and
  `mmap.queue.entryIteratorPendingDataIdleStrategy`. Once an entry has been read, they never idle.
- Lifecycle log level `mmap.mapping.lifecycleListener` = `LOG_DEBUG` (default), `LOG_INFO` or `LOG_WARN`.
- The module `mmap-perf`, a command line benchmark measuring mmap and Chronicle Queue latencies through the same
  harness, see the README.

### Changed
- The queue config `maxAppenders` accepts any value from 1 to 256 (was 1, 64 or 256) and defaults to 256 (was 64). It
  only limits the appender IDs of the queue instance opened with it, so instances with different limits can share a
  queue.
- Javadoc for all public API and configuration packages.

### Fixed
- Appender overwriting the last entry of a reused appender ID.
- The method `AppendingContext.ensureCapacity` crossing a payload region.
- Rolling file mappers leaking the mappings of evicted files.
- Region mappers with an LRU cache corrupting their cache lists, in particular when reusing regions whose unmapping
  was deferred.
- Async mapping (map-ahead) of rolling files made more stable, with a new lock-free cache of open files: cache slots
  no longer stay claimed forever after a failed file creation, contention no longer fails mapping, and files are
  created ahead again.
- An `AtomicArray` grown beyond its first block returning offsets within the block instead of array indices from
  `indexOfMin`, `lastIndexOfMin`, `indexOfMax`, `lastIndexOfMax` and to the function of `computeIfPresent`.
- The method `FileLocks.acquireLock` spinning forever after a timeout.
- Fixed mappings at offsets not aligned to the mapping granularity.
- Read-only files opened with write access on Windows.
- Configurators not falling back to their defaults, and sync default strategies starting an async mapping thread.
- Async map-ahead mapping beyond the file size limit.
- Searching the last entry looping or overflowing when indices reach `Index.MAX`.
- Files left open when creating a fixed mapping or the appender ID pool failed, which prevented deleting them on
  Windows.

### Dependencies
- Agrona 2.7.0 (was 2.6.1).

## 1.0 (2026-10-06)

First (draft) release.

- The `mmap-region` module: memory mapped file regions exposed as Agrona buffers, through fixed, region, elastic and
  adaptive mappings and mapping pools. Sync or async mapping strategies with region caches, async unmapping and async
  map-ahead of upcoming regions, over fixed-size, expandable or rolling files.
- The `mmap-queue` module: an off-heap queue on top of it, with lock-free concurrent appenders (up to 256), pollers,
  entry readers, entry iterators and index readers, configured per accessor kind through configurators and system
  properties.
