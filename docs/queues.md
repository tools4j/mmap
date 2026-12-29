# Queues
Contents:
* [Introduction](#introduction)
* [Quick example](#quick-example)
* [Concurrent Access](#concurrent-access)
* [Locks](#locks)
* [Entry length](#entry-length)
* [Huge pages](#huge-pages)
* [Durability](#durability)
  * [Sync mode](#sync-mode)
  * [Syncing](#syncing)
  * [Reading durable entries only](#reading-durable-entries-only)
  * [Syncer runtime and latency](#syncer-runtime-and-latency)
  * [Failures and warnings](#failures-and-warnings)
* [Checksums](#checksums)
* [Queue admin](#queue-admin)
  * [Validating and switching checksums](#validating-and-switching-checksums)
  * [Copying and compacting](#copying-and-compacting)
  * [Truncating and deleting unused files](#truncating-and-deleting-unused-files)
  * [Repairing after a crash](#repairing-after-a-crash)
  * [Command line tool](#command-line-tool)

## Introduction
Package `org.tools4j.mmap.queue.api` contains the queue types, with `Queue.open(..)` as the main entry point.
Configuration is in `org.tools4j.mmap.queue.config`, and the administration of a queue, with `QueueAdmin` as its
entry point, in `org.tools4j.mmap.queue.admin`.

Main classes:

| Class | Purpose |
|---|---|
| `Queue` | a queue stored in a directory, opened as defined by an `OpenMode`; creates appenders, pollers and readers, and closes them when it is closed |
| `Appender` | appends entries from a byte array or buffer, or zero-copy via `appending(..)` and `AppendingContext`; several appenders can append to the same queue concurrently |
| `Poller` | sequential retrieval of entries via an `EntryHandler` callback, which returns how to move to the next entry (see `Move`) |
| `EntryReader` | random access to entries by index |
| `EntryIterator` | iteration over entries from a start index, forward, backward or continuously, also returning entries appended later, like a continuous query |
| `IndexReader` | first and last index, and number of entries |
| `Durability` | syncing the entries to disk, and how far they are synced, see [Durability](#durability) |
| `QueueConfig`, `AppenderConfig`, `ReaderConfig`, `IndexReaderConfig` | configuration of the queue, appenders and readers; defaults can be set via system properties |

## Quick example
```java
try (Queue queue = Queue.open(new File("/tmp/myQueue"))) {

    //append: copy from a byte array or buffer, or encode in place (zero-copy) and commit
    Appender appender = queue.createAppender();
    appender.append("Hello".getBytes(StandardCharsets.US_ASCII));
    try (AppendingContext context = appender.appending()) {
        int length = context.buffer().putTextLatin1(0, "World");
        context.commit(length);
    }

    //poll: sequential retrieval via callback, the returned move determines the next entry
    Poller poller = queue.createPoller();
    while (poller.poll((header, buffer, offset, len) -> {
        //print: 0:Hello, 1:World
        System.out.println(header.index() + ":" + buffer.getTextLatin1(offset, len));
        return Move.NEXT;
    }) > 0);

    //read: random access by index
    EntryReader reader = queue.createEntryReader();
    try (ReadingContext entry = reader.reading(1)) {
        if (entry.hasEntry()) {
            MemoryBuffer buffer = entry.buffer();//World
        }
    }

    //iterate: forward, backward or continuously from a start index
    EntryIterator iterator = queue.createEntryIterator();
    try (IterableContext entries = iterator.readingFromLast().backward()) {
        for (Entry entry : entries) {
            MemoryBuffer buffer = entry.buffer();//World, Hello
        }
    }

    //index: first and last index, size
    IndexReader indexReader = queue.createIndexReader();
    long first = indexReader.firstIndex();//0
    long last = indexReader.lastIndex();//1
    long size = indexReader.size();//2
}
```
The full example is in
[QueueIntroTest](../mmap-queue/src/test/java/org/tools4j/mmap/queue/api/QueueIntroTest.java).

## Concurrent Access
Appenders, pollers and readers are not thread-safe: each thread needs its own instances. Multiple appenders can
append to the same queue concurrently, and pollers and readers can read the queue while entries are being appended.

Several processes can open the same queue at the same time, appending and reading concurrently as threads do: each
process opens its own `Queue` instance on the directory, and entries appended in one process are visible to the readers
of all others. Creating the queue files is guarded by a file lock (see [Locks](#locks)), so processes may open a queue
concurrently with `OpenMode.OPEN_OR_CREATE`, which creates it once (`CREATE` succeeds in one process only, and
`RECREATE` fails while another queue instance has the queue open for writing, and must only be used while no other
process reads it); a reader in a process started before the queue exists can open it with `READ_ONLY_LAZY`, as long
as the parent directory of the queue exists. Appender IDs are kept in the queue's meta file, shared by all processes,
with up to 256 appenders at a time; the IDs of a process that crashed stay taken until the first writer opens the
queue again, when no writer is alive, or until released, see [Queue admin](#queue-admin). Syncing is shared as well:
the durable index and a failed sync are seen by all processes, see [Durability](#durability). Closing a queue closes
only the instances of its own process.

Closing a queue also closes the appenders, pollers and readers created through it that are still open, but it does not
stop the threads using them: closing one while another thread still uses it can crash the JVM, as its memory is
unmapped. Close the queue only once those threads have finished, with a happens-before edge such as `Thread.join()`
or a volatile flag they set when done; preferably each thread closes its own instances. Before closing any of them,
the queue warns through its error listener of each one still open that another thread created, so that the warning
precedes a crash if that thread still uses it (with a synchronous log appender).

## Locks
The queue directory holds the data files, ending in `.mmq`, and empty lock files, ending in `.lck`, which the
processes lock to coordinate, with locks of the operating system, released when the process holding them ends, also
by a crash:
* the open lock `<name>_open.lck`, held while a queue instance opens or closes for writing, while it opens for reading,
  and while `QueueAdmin` changes the queue
* the writer lock `<name>_writ.lck`, held shared by every queue instance open for writing, so that a writer that is
  alive can be told apart from one that crashed
* the reader lock `<name>_read.lck`, held by a reader while it tests whether a writer is alive
* a growth lock per growing file stream, `<name>_head.lck` for the header files and `<name>_data_<id>.lck` for the
  payload files of each appender ID, held while a file is created, initialised or extended

The open, writer and reader lock files are created with the queue, the growth locks when first needed. [Locks in the
crash recovery documentation](crash-recovery.md#locks) describes who holds which lock in which mode, and why.

Locks of the operating system belong to the process on Linux and macOS, and closing any descriptor of a lock file
releases all locks of the process on it, so a process using a queue must never open its lock files, by whatever means,
such as copying them; checking their existence, size or attributes opens none. The data files are never locked, and
opening them affects no lock, but they change while the queue is used: read and change the queue through its API and
`QueueAdmin`.

## Entry length
An entry is stored in the payload file of its appender as an 8-byte header, the data length and a checksum of the data
(`EntryHeader`), followed by its data, at a position that is a multiple of 8, so that the data is 8-byte aligned.
Payload regions are mapped with an overlap beyond their end (see
[Region overlap](mappings.md#region-overlap)), so that an entry is accessible in one piece from the region it starts
in, also across a region end or the end of a payload file. Two entry lengths follow from the queue layout, available
through `Queue.layout()`:
* the **safe entry length**, equal to the payload overlap size, `QueueLayoutConfig.safeEntryLength()`: an entry up
  to this length fits at every position, and it is the capacity of `Appender.appending()` by default
* the **max entry length**, the payload region size plus the payload overlap size minus 8 bytes,
  `QueueLayoutConfig.maxEntryLength()`, for `Appender.appending(capacity)` and the `append(..)` methods: a longer entry
  that does not fit at the next position starts at the next payload region instead, leaving the rest of the current
  region unused

The payload overlap size is part of the queue layout, stored when the queue is created. Unless set through
`QueueConfigurator.payloadOverlapSize(..)`, it is chosen when the queue is created: 0 on `hugetlbfs`, elsewhere 64 KB or
the value of system property `mmap.queue.payloadOverlapSize`, if not set of `mmap.mapping.overlapSize`. It is a
non-negative multiple of 4096 up to the payload region size, of 4096 rather than of the page size, so that a queue moves
between systems with different page sizes, for instance from x86 to a Mac with 16 KB pages, where an overlap that is not
a page multiple only maps a few unused KB of address space; on `hugetlbfs` it must be 0 or a multiple of the huge page
size. Opening a queue fails with a configuration that does not meet this, also the unset 64 KB with a payload region
smaller than that, and also if the queue exists already and its stored layout is used. An existing queue on `hugetlbfs`
whose stored layout does not fit there, as of a queue copied there, fails to open too. Payload files are physically
larger than the max payload file size by the overlap size.

The capacity of `Appender.appending()` is set per appender through `AppenderConfig.appendingCapacity()` (system
property `mmap.queue.appenderAppendingCapacity`), by default the safe entry length, or 1 KB for a queue without
payload overlap, where any entry may start at the next payload region. A capacity above the safe entry length starts
an entry at the next payload region if the capacity does not fit at the next position, leaving up to the capacity
unused per region.

## Huge pages
A queue in a directory on `hugetlbfs` maps all its files with huge pages (see [Huge pages](mappings.md#huge-pages)). Its
layout must fit the huge page size: the header and payload region sizes and the min and max header and payload file
sizes must be multiples of it, the payload overlap size 0 or a multiple. The defaults fit 2 MB huge pages, with the
payload overlap 0 unless set, so that the appending capacity is 1 KB by default; 1 GB huge pages need larger region and
min file sizes. The queue does not sync (sync mode `ON` is rejected), and its meta file is one huge page long. Creating
a queue with a layout that does not fit fails naming the property to set, and an existing queue whose stored layout does
not fit, as of a queue copied there, fails to open: copy it with a layout for `hugetlbfs` through
`QueueAdmin.copyTo(..)` instead.

## Durability
Entries are durable once they are synced to disk: they then survive a crash of the machine or a power loss, not only
a crash of the process. Appending only writes to the page cache of the operating system; syncing writes the pages to
disk and waits until they are written, which takes milliseconds rather than the microseconds of appending.

### Sync mode
Whether a queue syncs its entries to disk is part of the queue layout, stored when the queue is created, as all
writers of a queue must agree on it: `SyncMode` `ON`, `OFF` or `AUTO` (system property `mmap.queue.syncMode`, or
`QueueConfigurator.syncMode(..)`). The default `AUTO` is off for a queue in memory, on a file system of type `tmpfs`,
`ramfs` or `hugetlbfs`, for instance a queue in `/dev/shm` used to exchange data between processes, and on otherwise:
it is off only if the file system is known to be in memory, since syncing in memory only costs time, whereas not
syncing on disk loses entries on a crash of the operating system. `SyncMode.resolve(directory)` tells how `AUTO`
resolves in a directory before a queue is created there, and `Queue.layout().syncMode()` returns the stored mode, `ON`
or `OFF`. Set the mode explicitly where `AUTO` cannot tell, for instance on a RAM disk of macOS or Windows.

### Syncing
`Queue.durability()` returns the queue's `Durability`, thread-safe:
```java
Durability durability = queue.durability();
long index = appender.append(bytes);
durability.requestSync(index);//returns right away
long durable = durability.sync(index, 1, TimeUnit.SECONDS);//waits until synced, or for at most a second
long durableIndex = durability.durableIndex();//entries up to it are on disk
SyncState state = durability.syncState();//OFF, OK, RECOVERY_PENDING, ABORTED or FAILED
```
A syncer syncs the entries in rounds, in the background: each round syncs all entries appended since the previous
one, by all appenders of all processes, payloads first, then headers, and then raises the durable index. Requests of
several threads and processes are served together by the next round, so a round costs about the same whether it syncs
one entry or many. The durable index is shared by all instances of the queue, also in other processes, and only ever
raised. An index not appended yet can be requested too, but only covers the entries appended until a round finds no more
entries: later entries need a new request, so that a request far ahead does not keep every append synced right away.
`Durability.sync(..)` requests its index again while it waits, syncing every entry right away as it is appended until
the index is durable or the time elapsed; to sync only the entries appended so far, pass an index already appended.

A queue instance that can append syncs in the background at an interval, every millisecond by default
(`DurabilityConfigurator.syncInterval(..)`, or system property `mmap.queue.syncInterval`, e.g. `10ms`; `0` syncs on
request only), and right away on request. Syncing starts when the queue is opened, or with the first request if it
syncs on request only; `Durability.startSyncing()` starts it up front then, as starting allocates once.

The interval sets how often the disk is flushed while entries are appended: every millisecond, up to a thousand flushes
a second of the pages written since the last. That keeps entries durable within a few milliseconds, but so many small
writes can congest the write cache of a consumer SSD and cause latency spikes. An interval of 5 to 20 ms still makes
entries durable promptly, and one of 100 to 500 ms spares a consumer SSD; entries needed durable sooner are requested
with `Appender.requestSync()`, `sync(..)` or `Durability.requestSync(..)`, served right away whatever the interval.

Syncing at an interval leaves out the pages the appenders are likely still writing, unless a requested entry is in
them: the aligned window around each appender's last payload, and the one around the header of the next entry.
Syncing them would make the appender's next writes to them take page faults, also to pages populated ahead and not
written yet, as the operating system write-protects whole page cache folios, and write them again once more is
appended. The window is best the largest folio the file system uses (`mmap.queue.activeWindowSize`, in bytes; default
2 MB, the largest with 4 KB pages), so that syncing up to it cleans no folio still being written, and a window the
appender leaves within a round is never synced while being written. Windows still being written a round later are
synced once 10 ms have passed since they were last synced (`DurabilityConfigurator.activeWindowSyncInterval(..)`, or
`mmap.queue.activeWindowSyncInterval`; 0 syncs them in every round), so entries are durable within that time plus one
interval; the pages before them are written to disk all the same,
which keeps the operating system from throttling the appenders for dirty memory.

An appender requests or waits for the entries appended through it: `Appender.requestSync()` and `sync(maxWait, unit)`
sync up to `Appender.lastAppendedIndex()`, the last entry appended through this appender, and `isSynced()` tells whether
it is durable, for instance to spin on after `requestSync()`. Closing an appender requests its entries to be synced,
without waiting, and closing the queue syncs the requested entries before it returns, waiting up to the close timeout
(`DurabilityConfigurator.closeTimeout(..)`, or `mmap.queue.syncCloseTimeout`; default 10 s). The final sync runs during
the first four fifths of the timeout; a timeout is reported to the error listener, as entries may not be durable then.

### Reading durable entries only
Appenders and readers report the durability of the queue themselves, as they implement `DurabilityStatus`:
`durableIndex()` and `syncState()`, used by the thread owning them like their other methods. `Queue.durability()`
returns the queue's own `Durability`, which is thread-safe, to share with other threads, for instance for monitoring.

Readers can be restricted to durable entries, for instance to forward only entries that survive a crash: with
`ReaderConfigurator.durableOnly(true)`, or the system properties `mmap.queue.pollerDurableOnly`,
`mmap.queue.entryReaderDurableOnly` and `mmap.queue.entryIteratorDurableOnly`, a poller, entry reader or entry iterator
reads the entries up to the durable index only, and the later ones once they are synced. A durable-only reader of a
queue that does not sync is rejected when created, or when first used once a lazily opened queue exists.
`IndexReader.lastIndex()` and the other index methods of an entry reader describe the entries it can read, the
durable ones if durable only, and `lastCommittedIndex()` the last entry appended to the queue, durable or not:
```java
EntryReader reader = queue.createEntryReader(ReaderConfig.configureEntryReader().durableOnly(true));
long lastDurable = reader.lastIndex();
long lastCommitted = reader.lastCommittedIndex();//entries after lastDurable are not synced yet
```

### Syncer runtime and latency
Rounds run on a syncer runtime, a background thread shared by the queues of the JVM by default
(`mmap.queue.syncerRuntimeSharingPolicy`: `SHARED`, `PER_THREAD` or `INDIVIDUAL`, or
`DurabilityConfigurator.syncerRuntime(..)`). It idles with back-off by default, parking up to a millisecond
(`mmap.queue.syncerRuntimeIdler`, an `IdleMode` such as `BUSY_SPIN`, or
`DurabilityConfigurator.syncerRuntimeUsing(..)`). **For syncing on the hot path, let the syncer busy spin**: the park
adds up to a millisecond to every sync, which dominates the sync itself on a fast disk. On a MacBook (apfs), the time
from claiming a 100-byte entry until a reader of durable entries only reads it was:

| Syncer idler | Sync requested | p50 | p99 |
|---|---|---|---|
| back-off (default) | after every entry, or interval 1 ms | 0.8 ms | 1.5 ms |
| busy spin | after every entry | 80–100 µs | 150–200 µs |
| busy spin | interval 10 µs or 50 µs, no requests | 100 µs | 200 µs |

Busy spinning costs a CPU; with it, a short sync interval makes requests unnecessary. `Durability.sync(..)` waits
with a back-off of spinning, yielding and parking too; for the lowest latency, request the sync and spin on
`Appender.isSynced()` or `durableIndex()` instead. Requesting a sync after a batch of entries delays its first entry
by the time it takes to fill the batch. On macOS, rounds following each other back to back at about 100 MB/s or more
stalled for about a second now and then, which a sync interval of a millisecond avoided.
[Benchmarks](benchmarks.md#durability) measures this on a machine with `mmap-perf-sync`.

### Failures and warnings
A sync that fails stops syncing of the queue, in all processes: the state is then `FAILED`, and the durable index
stays where it is, as the operating system may report later syncs as successful although the data did not reach the
disk after a failed one. The entries themselves are intact. Other errors, for instance a file that cannot be mapped,
abort syncing of the queue instance only: the state is then `ABORTED`, until `Durability.startSyncing()` starts it
again or the queue is reopened. Requests and waits throw in both states.

The syncer warns through the error listener of the queue, each at most once per minute, and once it caught up again:
* when it **falls behind**: entries are appended faster than they are synced for 5 seconds, and the backlog grows
* when it **lags behind**: the entries committed when it got busy, with a backlog of more than one round, are not
  synced after the max sync lag (`DurabilityConfigurator.maxSyncLag(..)`, or `mmap.queue.maxSyncLag`; default 1 s,
  `0` not warning); the warning states how long they take, projected from the progress so far
* when a round **stalls**: a single round takes longer than the max sync round time
  (`DurabilityConfigurator.maxSyncRoundTime(..)`, or `mmap.queue.maxSyncRoundTime`; default 200 ms, `0` not warning);
  a round syncs at most 64 MB, which a disk usually syncs in milliseconds, so a longer round points to a disk or
  file system that stalls, or that is slow

Entries after the durable index may be lost on a crash of the machine, also partly: the operating system writes pages
back in any order. The first writer to open the queue after a writer crashed recovers it, as defined by the recovery
mode (`DurabilityConfigurator.recoveryMode(..)`, or `mmap.queue.recoveryMode`; default `MANUAL`, failing with a
`RecoveryRequiredException` instead of removing invalid entries), see [crash recovery](crash-recovery.md). Readers that
open the queue before it is recovered, while no writer is alive, wait until a writer has recovered it: their pollers
return `Poller.PENDING_RECOVERY`, and `syncState()` returns `RECOVERY_PENDING`. On macOS, `msync` does not flush the
drive's write cache, so recently synced entries may still be lost on a power loss.

## Checksums
With checksums, the appender stores a CRC-32C with each entry: of the data length and data, continued with the entry
index, which is not stored, so that it also detects an entry header pointing to the payload of another entry. Readers
don't verify entries themselves: `EntryHeader.storedChecksum()` returns the stored checksum, and
`EntryHeader.computeChecksum()` computes it from the entry as stored now; they differ if the entry is corrupt. Without
checksums, both return 0. An entry whose stored length is corrupt is read as an entry without data rather than
throwing, and fails the comparison. Computing the checksum reads the entry data once more when appending, using the
JVM's CRC intrinsics.

Whether entries have checksums is part of the queue layout, stored when the queue is created: `ChecksumMode` `ON`, `OFF`
or `AUTO` (system property `mmap.queue.checksums`, or `QueueConfigurator.checksumMode(..)`). The default `AUTO` follows
the [sync mode](#sync-mode): checksums are on if the queue syncs its entries to disk, and off otherwise, as they detect
almost nothing in memory (`ChecksumMode.resolve(syncMode)`). `Queue.layout().checksumMode()` returns the stored mode,
`ON` or `OFF`.

`QueueAdmin` validates the checksums of an existing queue, or switches them on or off, see
[Queue admin](#queue-admin).

## Queue admin
`QueueAdmin` (package `org.tools4j.mmap.queue.admin`) maintains an existing queue: it shows its status, validates and
switches checksums, copies, compacts, truncates and repairs the queue, deletes unused files, and breaks stale locks. It
holds nothing between operations; each operation takes the access it needs while it runs:
```java
QueueAdmin admin = QueueAdmin.of(new File("/tmp/myQueue"));
QueueLayoutConfig layout = admin.layout();
long size = admin.size();
admin.validateChecksums(index -> System.out.println("invalid entry: " + index));
admin.enableChecksums();//or disableChecksums()
```
`layout()`, `size()`, `status()`, `inspect(..)` and `validateChecksums(..)` only read the queue, also while appenders
are running, or if it requires recovery after a crash, without opening it, and need no write access. The operations
changing the queue do so with exclusive access: they hold the queue's open lock (`<name>_open.lck`), so that opening
the queue waits until they are done, and its writer lock (`<name>_writ.lck`), so that they fail if a queue instance is
open for writing; instances opened read-only may stay open. An appender that crashed keeps its ID until the first writer
to open after all writers are gone releases all IDs: while other writers are running, `releaseAllAppenderIds()` or
`releaseAppenderIds(ids)` release such IDs, but only once the appenders holding them are known to be no longer
running, as two appenders with the same ID corrupt the queue.

### Validating and switching checksums
`validateChecksums(..)` reports each entry whose stored and computed checksums differ, or whose length or payload is
invalid. It only reads the queue, also while appenders are running, as the appender writes length and checksum before
publishing the entry, so it validates the entries appended so far. It ends at the first missing header, as an entry
after it may be one whose append commits out of order; `inspect(..)` passes the entries after it too.

`enableChecksums()` and `disableChecksums()` change the queue with exclusive access. Queue instances opened for
writing afterwards use the new mode, but the layout and the readers of instances opened read-only before keep the
previous one: close them first, or reopen them afterwards. `enableChecksums()` computes and stores the
checksum of every entry, syncs the payload files to disk and only then sets the mode, so that an interrupted call leaves
the queue without checksums and can be repeated. `disableChecksums()` only changes the mode; the stored checksums are
ignored from then on.

### Copying and compacting
`copyTo(dir)` copies the queue to a new queue in another directory, with exclusive access, so that the copy is a
consistent snapshot; `copyTo(dir, false)` copies the entries appended so far, also while appenders are running. A copy
validates the checksums of the entries it copies and keeps their indices, and is synced to disk before `copyTo(..)`
returns. `copyTo(..)` with a layout and a filter creates the copy with another layout, for instance other region sizes
or checksums switched on, and removes the entries the filter rejects, for instance corrupt ones, which fail the copy
otherwise; the entries after a removed entry move down by one index per entry removed before them, so indices stored by
applications must be adjusted:
```java
admin.copyTo(new File("/tmp/myQueueCopy"), true, admin.layout(),
        entry -> entry.storedChecksum() == entry.computeChecksum(),
        index -> System.out.println("removed corrupt entry: " + index));
```
`compact()` rewrites the queue in place with one appender, with exclusive access, so that its entries are stored
densely; like `copyTo(..)`, it validates the checksums, and also takes another layout and a filter.
`deleteEntries(indices)` removes the given entries by compacting the queue. All queue instances must be closed first. A
compaction copies the queue into a directory inside the queue directory, syncs it, and then sets a flag in the meta
file from which it completes even if interrupted: it replaces the queue files with the copied ones, and finally writes
the layout of the copy, clearing the flag. While the flag is set, the queue cannot be opened; the next operation with
exclusive access, for instance `compact()` again, completes it.

### Truncating and deleting unused files
`truncate(size)` removes the entries from the given size on, with exclusive access; the other entries keep their
indices. After a crash, [repair](#repairing-after-a-crash) the queue instead: a repair finds the invalid entries itself,
and marks the queue clean, so that the next writer opens without recovery. The files of removed entries are kept and
used again by the entries appended next; `deleteUnusedFiles()` deletes the files no entry refers to, with exclusive
access: the payload files of appender IDs without entries, and the rolled payload and header files after the last one an
entry refers to.

### Repairing after a crash
After a crash, the first writer to open the queue recovers it, or, with the default recovery mode `MANUAL`, fails with
a `RecoveryRequiredException` if it would have to remove entries; then the queue is repaired with `QueueAdmin`:
```java
QueueStatus status = admin.status();//writer alive, terms, durable index, findings after it
Findings findings = status.findings();//null if the queue does not sync, or a writer is alive
long removed = findings.removedBy(RepairStrategy.TRUNCATE_AT_FIRST_INVALID);//what this repair would remove
admin.repair(RepairStrategy.TRUNCATE_AT_FIRST_INVALID);//or REMOVE_INVALID, TRUNCATE_TO_DURABLE, or a RepairDecider
```
`inspect(fromIndex, inspector)` passes the entries one by one, invalid ones and gaps included, and `breakLocks()`
breaks the locks a crashed host left on a network file system. See [crash recovery](crash-recovery.md), which
describes the recovery modes, the repair strategies and deciders, and what to do on a network file system.

### Command line tool
The command line tool `mmap-admin` does the same from a shell, one command per `QueueAdmin` operation. Its distribution,
`mmap-queue-<version>-admin.zip`, contains the start scripts `bin/mmap-admin` and `bin/mmap-admin.bat` and the jars of
mmap-queue, mmap-mapping and mmap-core; from source, `./gradlew :mmap-queue:installDist` installs it to
`mmap-queue/build/install/mmap-admin`.
```
mmap-admin <queue-dir> info                       # the status: layout, entries, writer, findings after a crash
mmap-admin <queue-dir> dump [<from> [<to>]] [--invalid] [--hex]  # the entries, with their data in hex
mmap-admin <queue-dir> validate-checksums         # lists invalid entries, exit code 1 if there are any
mmap-admin <queue-dir> enable-checksums
mmap-admin <queue-dir> disable-checksums
mmap-admin <queue-dir> copy <dir> [--live]        # copies to a new queue, with --live while appenders are running
mmap-admin <queue-dir> compact                    # rewrites the queue in place with one appender
mmap-admin <queue-dir> delete-entries <index>...  # removes entries, the later ones move down
mmap-admin <queue-dir> truncate <size>            # removes the entries from the given size on
mmap-admin <queue-dir> repair --truncate-at-first-invalid|--remove-invalid|--truncate-to-durable [--dry-run]
mmap-admin <queue-dir> repair --interactive [--dry-run]   # decides per entry, then asks before applying
mmap-admin <queue-dir> delete-unused-files                # deletes the files no entry refers to
mmap-admin <queue-dir> release-ids [<id>...]      # appender IDs left by crashed processes, all if none given
mmap-admin <queue-dir> break-locks                # stale locks of a crashed host, see docs/crash-recovery.md
```
It runs on the class path of an application using mmap-queue too, with the JVM options of the library:
`java --add-exports=java.base/jdk.internal.misc=ALL-UNNAMED -cp <class path> org.tools4j.mmap.queue.tool.QueueAdminTool`.
