# Crash recovery
Contents:
* [Introduction](#introduction)
* [Quick example](#quick-example)
* [Sync file](#sync-file)
* [Locks](#locks)
* [Opening and closing a writer](#opening-and-closing-a-writer)
* [Opening a reader](#opening-a-reader)
* [Recovery](#recovery)
* [Copies](#copies)
* [Repair](#repair)
* [Why it is safe](#why-it-is-safe)

## Introduction
A queue that syncs its entries to disk promises that the entries up to the durable index survive a crash. The entries
after it may not survive a crash of the machine, or only some of them: the operating system writes pages back to disk
in any order, so after a power loss or a reboot, entries after the durable index may be missing (a gap in the
headers) or torn (a payload that fails its checksum). The same applies to a copy of a queue taken while it was being
appended to.

A crash of the JVM alone loses nothing: the entries are in the page cache of the operating system, which writes them
back as usual. Since the appender writes the payload and its checksum before it publishes the entry, every committed
entry is complete.

So a queue is recovered after every writer crash, whatever the cause: the first writer to open validates the entries
after the durable index and, depending on the recovery mode, truncates the queue at the first invalid entry. After a
crash of the JVM, all entries are valid and nothing is removed. Readers opened before that wait until the queue is
recovered.

## Quick example
```java
QueueConfig config = QueueConfig.configure()
        .durabilityConfig(DurabilityConfig.configure().recoveryMode(RecoveryMode.MANUAL));
try (Queue queue = Queue.open(new File("/data/orders"), OpenMode.READ_WRITE, config)) {
    //...
} catch (RecoveryRequiredException e) {
    //entries would be lost: inspect with "mmap-admin /data/orders info", then repair
}
```
```
mmap-admin /data/orders info                      # state, invalid entries, what each repair keeps
mmap-admin /data/orders dump --invalid --hex      # the bytes of the invalid entries
mmap-admin /data/orders repair --interactive      # accept or reject each invalid entry, then truncate
```

## Sync file
The sync file of the queue (`<name>_sync.mmq`) holds the state that recovery relies on:

| Field | Written by | Meaning |
|---|---|---|
| durable index | the syncer, after each sync | the entries up to it are on disk |
| failed flag | the syncer, if a sync fails | syncing stopped, until the queue is repaired |
| term | the first writer, when it opens, after any recovery | the current period of writing: first open to last close |
| closed term | the last writer, when it closes with all entries durable | the last term that ended cleanly |
| file ID | the creator of the queue, and the first writer with the term | ID of the sync file: inode (Linux, macOS), file index (Windows) |

The queue is **clean** if the closed term equals the term and the file ID is that of the sync file: no writer has
opened since the last clean close, the queue is not a copy, and there are no entries after the durable index. A new
queue is clean: both terms are zero, and the file ID is written when the sync file is created. A copied
or restored file gets a new ID, unlike a file that is moved or renamed.

## Locks
Whole-file locks of the operating system on empty lock files, ending in `.lck`, which are only ever locked, never read
or written, and released when the process holding them ends, also by a crash:

| Lock | File | Mode | Held by | Held for | Purpose |
|---|---|---|---|---|---|
| open | `_open.lck` | exclusive | writer | its open or close | opens and closes one at a time |
| | | exclusive | admin | an operation changing the queue | nobody opens meanwhile |
| | | shared | reader | its open | sees no writer half opened or closed |
| writer | `_writ.lck` | shared | open writer | while open | marks the writer alive |
| | | exclusive | writer, reader | a try, released at once | tests: try fails ⇔ a writer is alive |
| | | exclusive | admin | an operation changing the queue | no writer, and so no appender, is alive |
| reader | `_read.lck` | exclusive | reader | its writer lock test | one test at a time: a test fails another's try |

The open, writer and reader lock files are created with the queue. The open lock also guards creating the queue.
`QueueAdmin` holds the open lock and the writer lock exclusively while it changes the queue, and fails if a writer is
alive; readers may stay open. Appender IDs held without a writer alive are those of crashed writers, which the first
writer releases.
Recreating the queue (`OpenMode.RECREATE`) also takes the writer lock exclusively, and fails if a writer is alive.

Data files are never locked: on Linux and macOS, closing any descriptor of a file releases all locks of the process on
it, so a lock on a data file would be lost whenever the process closed the file, also through code reading it. Each
data file, or stream of rolling files, that grows has its own lock file instead, named after it, e.g. `_head.lck` for
the header files, held exclusively while a file of the stream is created, initialised or extended. Lock files are kept
when the queue is recreated or compacted, as other processes may hold or open locks on them.

## Opening and closing a writer
A writer is a queue instance opened for writing. It opens:
```
lock the open lock exclusively
    if the writer lock cannot be taken exclusively:     // another writer is alive
        take the writer lock shared
    otherwise, this is the first writer:
        release all appender IDs                        // no writer is alive, so no ID is in use
        if not clean: recover the queue                 // may fail in MANUAL mode, see below
        term = term + 1, file ID, synced to disk        // before the first entry is appended
        release the exclusive writer lock, take it shared
release the open lock
```
The first writer reports the appender IDs it released as a warning through the error listener.

It closes, after its final syncs:
```
lock the open lock exclusively
    release the shared writer lock
    if the writer lock can be taken exclusively:        // this was the last writer
        if all entries are durable: closed term = term, synced to disk
        release the writer lock
release the open lock
```

## Opening a reader
A reader is a queue instance opened read-only. It opens:
```
lock the open lock shared                                                         // read access only
    if clean, or the sync failed:               go                                // see Repair
    otherwise, if the lock files are writable:
        lock the reader lock exclusively
            if a writer is alive:               go                                // writer lock: exclusive try fails
            otherwise:                          recovery is due                   // the try succeeded, released at once
        release the reader lock
    otherwise:                                                                    // e.g. on a read-only file system
        check the entries read only                                               // as a recovery would
            if none is invalid:                 go
            otherwise:                          fail (RecoveryRequiredException)
release the open lock
if recovery is due:                             wait for a new term, then go      // holding no lock
```
While a reader waits, holding no lock, its pollers return `Poller.PENDING_RECOVERY`, its iterators and entry readers
find no entries, and `syncState()` returns `SyncState.RECOVERY_PENDING`. Waiting reads the term once per poll, and
allocates nothing. Once a writer has opened, the readers read the queue as usual. A reader opened lazily, before the
queue exists, opens like this once the queue appears. Readers of a queue that does not sync open as usual.

A reader needs write access to the writer and reader lock files only. Without it, for instance on a read-only file
system or a read-only snapshot, a reader of a queue that is not clean checks the entries itself, as a recovery would
(see [Recovery](#recovery) and [Copies](#copies)), but without changing anything: it opens if none is invalid, and
fails otherwise, as the queue cannot be recovered where it is; copy it to a writable location to recover it, for
instance with `QueueAdmin.copyTo(..)` and a filter removing invalid entries. Without checksums, any entry after the
durable index fails the check. A writer may be alive elsewhere, for instance on the host of a read-only mount in a
container; the check passes then, as that writer recovered the queue, but two appenders committing out of order may
rarely leave a gap that fails it, and opening again succeeds.

## Recovery
The first writer scans the headers after the durable index up to the end of the header files, as an invalid entry may be
followed by valid ones. An entry is invalid if its header is missing while a later one is not (a gap), if its payload is
missing or its length invalid, for instance in a copy, or if its checksum fails. What happens then depends on the
recovery mode (`DurabilityConfigurator.recoveryMode(..)`, or `mmap.queue.recoveryMode`):

| Mode | Recovery |
|---|---|
| `AUTO_TRUNCATE_AT_FIRST_INVALID` | removes the first invalid entry and all after it |
| `AUTO_TRUNCATE_TO_DURABLE` | removes all entries after the durable index, also valid ones |
| `MANUAL` (default) | keeps all entries if all are valid, else fails with `RecoveryRequiredException`, changing nothing |

Without checksums, a torn payload with a valid length cannot be detected: the automatic modes keep the entries up to the
first gap or missing payload, and `MANUAL` fails if there are any entries after the durable index. Removed entries are
reported as a warning through the error listener. The mode of the first writer applies.

`AUTO_TRUNCATE_TO_DURABLE` gives the same result after any crash, but after a crash of the JVM, readers of other
processes may have read entries it removes; use it with readers reading durable entries only.

A failed sync is not recovered automatically: the queue cannot be opened for writing until it is repaired, also not
by a writer joining others still open. Readers read it as before, with sync state `FAILED`.

## Copies
A copy of a queue gets new files, so its file ID differs from the one stored, and the copy is not clean. Its durable
index is not trusted either: a copy is not known to be on disk, as copying does not sync the files, and copied file
by file while writers were appending, the sync file may have been copied after the header and payload files, with a
durable index beyond the entries they contained, or before, looking clean while later entries were copied. So the
first writer of a copy recovers it as a queue without durable entries: it scans all entries, from the first one, and
recovers as above, then resets the durable index and syncs the entries kept, in the background, like any entries
appended; durable-only readers of the copy read them as they are synced. So `AUTO_TRUNCATE_TO_DURABLE` removes all
entries of a copy, and `MANUAL` fails for a copy without checksums that has entries, as none can be checked; open it
once with `AUTO_TRUNCATE_AT_FIRST_INVALID` instead, which keeps the entries up to the first gap or missing payload,
or copy it with `QueueAdmin.copyTo(..)`, which creates a new queue, synced. Then the first writer writes the file ID
of the copy.

A copy of a queue closed cleanly, for instance one restored from a backup, is scanned and synced once as well, which
reads all its entries. Readers of a copy wait until a writer has opened it. A copy taken as an atomic snapshot of the
file system is like a queue after a power loss, and is recovered the same way.

## Repair
`QueueAdmin.repair(strategy)` recovers the queue with exclusive access, also after a failed sync, and fails if a
writer is alive. It finds the invalid entries as a recovery does, after the durable index, or from the first entry of a
copy or of a queue that does not sync, and removes entries as defined by the strategy. If the queue syncs, it then
syncs the queue files to disk, sets the durable index to the last entry kept, clears the failed flag, and starts a term
and ends it at once, so that the queue is clean: the next writer opens without recovery, and readers waiting for a
recovery read the queue. A queue that is clean, and whose sync did not fail, is left as it is.

| Strategy | Repair |
|---|---|
| `TRUNCATE_AT_FIRST_INVALID` (default) | removes the first invalid entry and all after it |
| `REMOVE_INVALID` | removes the invalid entries only; the entries after them move down, and get new indices |
| `TRUNCATE_TO_DURABLE` | removes all entries after the durable index |

With an `InvalidEntryDecider`, each entry failing its checksum is decided first: accepted, which stores its checksum
anew, so the entry counts as valid; rejected; or the repair is aborted without changes. The decisions are applied
after the last one. The command line tool decides interactively with `repair --interactive`, showing the bytes of each
entry.

Removing an entry while keeping a later one may break the order of events an application relies on, for instance a
cancel whose order was removed; truncating at the first invalid entry keeps a consistent history.

After a failed sync, fix its cause first, for instance a full or failing disk. The repair checks the entries as they
are in the page cache of the operating system, which may differ from those on disk after a failed sync, as the
operating system may drop the error and mark the pages written; restart the machine before repairing to check the
entries as they are on disk.

## Why it is safe
* Writers open and close with the open lock held exclusively, and readers open with it held shared, so nobody
  sees a writer half opened or half closed, and only one lock check runs at a time.
* A writer holds the writer lock only after the queue was recovered. So if a reader finds a writer alive, the queue
  was recovered while the page cache was intact.
* A crash releases the locks at any moment. Then a check may find a writer alive that just crashed: this is safe, as
  that writer had recovered the queue, and the page cache survived, since the checking process is alive. At worst,
  the appender IDs of the crashed process stay taken until all writers are gone, or until
  `QueueAdmin.releaseAppenderIds(..)` releases them.
* A crash during recovery leaves the term unchanged, so the next writer recovers again; truncating twice gives the
  same result.
* The term is synced to disk before any entry is appended, and the closed term only once all entries are durable,
  so a power loss can never make a queue look clean that is not.
* A copy never looks clean, as its file ID differs, and it is scanned from its first entry, so a copy inconsistent
  with its durable index is recovered too.
