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
  * [Command line tool](#command-line-tool)
  * [Interrupted repairs](#interrupted-repairs)
  * [After a failed sync](#after-a-failed-sync)
* [Network file systems](#network-file-systems)
  * [Stale locks](#stale-locks)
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
after the durable index and, depending on the recovery mode, truncates the queue at the first invalid entry, or, by
default, fails if it would have to remove any, leaving the decision to a [repair](#repair). After a crash of the JVM,
all entries are valid and nothing is removed. Readers opened before that wait until the queue is recovered.

## Quick example
```java
QueueConfig config = QueueConfig.configure()
        .durabilityConfig(durability -> durability.recoveryMode(RecoveryMode.MANUAL));//the default
try (Queue queue = Queue.open(new File("/data/orders"), OpenMode.READ_WRITE, config)) {
    //...
} catch (RecoveryRequiredException e) {
    //entries would be lost: inspect with "mmap-admin /data/orders info", then repair
}
```
```
mmap-admin /data/orders info                      # state, invalid entries, what each repair removes
mmap-admin /data/orders dump --invalid --hex      # the bytes of the invalid entries
mmap-admin /data/orders repair --interactive      # keep, remove or truncate at each invalid entry
```

## Sync file
The sync file of the queue (`<name>_sync.mmq`) holds the state that recovery relies on:

| Field | Written by | Meaning |
|---|---|---|
| durable index | the syncer, after each sync | the entries up to it are on disk |
| failed flag | the syncer, if a sync fails | syncing stopped, until the queue is repaired |
| term | the first writer, when it opens, after any recovery | the current period of writing: first open to last close |
| closed term | the last writer, when it closes with all entries durable | the last term that ended cleanly |
| file identity | the creator of the queue, and the first writer with the term | ID of the sync file, inode (Linux, macOS) or file index (Windows), and its birth time on Linux |
| boot ID | the first writer with the term | the host and boot that started the term, see [Network file systems](#network-file-systems) |

The queue is **clean** if the closed term equals the term and the file identity is that of the sync file: no writer
has opened since the last clean close, the queue is not a copy, and there are no entries after the durable index. A
new queue is clean: both terms are zero, and the identity is written when the sync file is created. A copied or
restored file gets a new identity, unlike a file that is moved or renamed. The inode number alone is not enough on
Linux, whose file systems reuse the inode numbers of deleted files at once: a backup restored where the queue was
deleted may get the inode number stored in it. The birth time tells them apart, as it cannot be set; it is read
through `statx` on Linux with Java 22 or later and native access enabled (see [JVM options](jvm-options.md)).
Without it, as on Java 17 to 21, only the inode number is compared, so restore a backup into a new directory, or copy
it with `QueueAdmin.copyTo(..)`. Windows and macOS do not reuse file IDs this way.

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
| header growth | `_head.lck` | exclusive | appender, syncer | creating and initialising, or extending a header file; the syncer opening one | one at a time, for all header files of the queue |
| payload growth | `_data_<id>.lck` | exclusive | appender, syncer | creating and initialising, or extending a payload file of its appender ID; the syncer opening one | one at a time, for all payload files of the ID |
| journal growth | `_jrnl.lck` | exclusive | admin | extending the repair journal, during a repair | one at a time |

The open, writer and reader lock files are created with the queue. The open lock also guards creating the queue.
`QueueAdmin` holds the open lock and the writer lock exclusively while it changes the queue, and fails if a writer is
alive; readers may stay open. Appender IDs held without a writer alive are those of crashed writers, which the first
writer releases. Recreating the queue (`OpenMode.RECREATE`) also takes the writer lock exclusively, and fails if a
writer is alive.

Data files are never locked: on Linux and macOS, closing any descriptor of a file releases all locks of the process on
it, so a lock on a data file would be lost whenever the process closed the file, also through code reading it. Each
data file, or stream of rolling files, that grows has its own lock file instead, a growth lock named after it, e.g.
`_head.lck` for the header files, held exclusively while a file of the stream is created and initialised, as one step,
or extended, and created when first needed. Code only syncing or probing an existing file, like the syncer, opens it
under the same lock, so only once its creator initialised it, and never changes it; a file a crashed creator left
short is extended by the next appender. The meta file, which also holds the appender IDs in use, and the sync file
need none: they are created at their full size under the open lock, and never grow. Lock files are kept when the queue
is recreated or compacted, as other processes may hold or open locks on them.

## Opening and closing a writer
A writer is a queue instance opened for writing. It opens:
```
lock the open lock exclusively
    if the writer lock cannot be taken exclusively:     // another writer is alive
        take the writer lock shared
    otherwise, this is the first writer:
        release all appender IDs                        // no writer is alive, so no ID is in use
        if not clean: recover the queue                 // may fail in MANUAL mode, see below
        term = term + 1, file identity, synced to disk        // before the first entry is appended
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
A copy of a queue gets new files, so its file identity differs from the one stored, and the copy is not clean. Its
durable index is not trusted either: a copy is not known to be on disk, as copying does not sync the files, and copied
file by file while writers were appending, the sync file may have been copied after the header and payload files, with a
durable index beyond the entries they contained, or before, looking clean while later entries were copied. So the first
writer of a copy recovers it as a queue without durable entries: it scans all entries, from the first one, and recovers
as above, then resets the durable index and syncs the entries kept, in the background, like any entries appended;
durable-only readers of the copy read them as they are synced. So `AUTO_TRUNCATE_TO_DURABLE` removes all entries of a
copy, and `MANUAL` fails for a copy without checksums that has entries, as none can be checked; open it once with
`AUTO_TRUNCATE_AT_FIRST_INVALID` instead, which keeps the entries up to the first gap or missing payload, or copy it
with `QueueAdmin.copyTo(..)`, which creates a new queue, synced. Then the first writer writes the file identity of the
copy.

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

Before repairing, `QueueAdmin.status()` shows what a repair would find, also while the queue is in use: whether a
change was interrupted, whether a writer is alive, the appender IDs held, the terms and the durable index, and, if the
queue syncs and no writer is alive, the findings after the durable index, with how many entries each strategy would
remove. `QueueAdmin.inspect(fromIndex, inspector)` passes the entries one by one, the invalid ones and gaps included,
with their appender ID, payload position and finding, for instance to look at them. Both read the queue files without
opening the queue, so that they work also for a queue that cannot be opened.

| Strategy | Repair |
|---|---|
| `TRUNCATE_AT_FIRST_INVALID` | removes the first invalid entry and all after it |
| `REMOVE_INVALID` | removes the invalid entries only; the entries after them move down, and get new indices; only with checksums |
| `TRUNCATE_TO_DURABLE` | removes all entries after the durable index; only for a queue that syncs |

`REMOVE_INVALID` requires checksums, as without them, a torn entry with a valid length cannot be detected.
`QueueAdmin.repair(decider)` asks a `RepairDecider` instead, for instance the user, or code validating the data as the
application defines it, which also works without checksums. It gets each invalid entry with its finding: `GAP`,
`MISSING_PAYLOAD`, `INVALID_LENGTH`, or `CHECKSUM`; in a queue that syncs without checksums also every other entry
after the durable index, as `UNCHECKED`. Entries with data, those failing their checksum and unchecked ones, are passed
for inspection.

| Decision | For | Repair |
|---|---|---|
| `KEEP` | `CHECKSUM`, `UNCHECKED` | keeps the entry; a failed checksum is stored anew, so the entry counts as valid |
| `REMOVE` | all | removes the entry, or the gap; the entries after it move down |
| `TRUNCATE` | all | removes the entry and all after it, without asking for them |
| `ABORT` | all | ends the repair, changing nothing |

The decisions are applied once all are made, so that the queue is unchanged if the decider aborts or fails. Removing
an entry while keeping a later one may break the order of events an application relies on, for instance a cancel whose
order was removed; truncating at the first invalid entry keeps a consistent history.

Only entries after the durable index are removed or moved: readers of durable entries only see no change, while
readers open during a repair may find other entries at the indices they read after the durable index.

### Command line tool
The command line tool `mmap-admin` (see [Command line tool](queues.md#command-line-tool)) repairs from a shell:
```
mmap-admin <dir> info                                             # status, findings, what each strategy removes
mmap-admin <dir> dump [<from> [<to>]] [--invalid] [--hex]         # entries with appender ID, position and finding
mmap-admin <dir> repair --truncate-at-first-invalid [--dry-run]   # or --remove-invalid, --truncate-to-durable
mmap-admin <dir> repair --interactive [--dry-run]                 # decides per entry, then asks before applying
```
A strategy, or `--interactive`, is required: the tool never picks one. `--dry-run` prints what a repair would remove
and changes nothing. The interactive repair asks what to do with each entry with a finding, `[k]eep`, `[K]eep all
following`, `[r]emove`, `[t]runcate here`, `[s]how` its data in hex, or `[q]uit`, then prints the plan and asks
`Apply? [y/N]`. It decides in two phases, so that no lock is held while the user thinks: the questions read the
entries without a lock, and applying replays the decisions through `repair(decider)`, which aborts, changing nothing,
if it finds an entry other than the one decided, for instance as a writer appended meanwhile.

### Interrupted repairs
Truncating clears the headers from the last one downwards, so the queue stays dense if this is interrupted, and the next
repair completes it. Moving entries is written ahead: while deciding, the repair writes the new headers of all entries
from the first one moved to the journal file `<name>_jrnl.mmq`, 8 bytes each, through a mapping with the system defaults
of mappings (`mmap.mapping.*`), so that a large repair needs no memory for them; it then syncs the file and sets the
repairing flag in the meta file, the commit point. Then it writes the headers, the checksums of the moved entries for
their new indices (the checksum covers the index), clears the headers after them, finishes as above, clears the flag and
deletes the journal. While the flag is set, the queue cannot be opened, also by older versions; the next operation of
`QueueAdmin` with exclusive access completes the repair from the journal first, which is repeatable, as it never reads
the headers it overwrites.

### After a failed sync
Fix the cause of the failure first, for instance a full or failing disk. After a failed sync, the operating system may
drop the error and mark the pages clean, although they are not on disk: the page cache still holds the entries as
written, so a repair finds them valid, and a sync writes nothing. So the repair writes every page of the entries kept
after the durable index, and of their headers, once more, with an atomic write of the value it holds, marking the
page dirty, before syncing them. If the page cache still holds the entries, they now reach the disk; if they were
evicted and read back from disk, the repair checked them as they are on disk; and if the disk still fails, the sync
fails again, and so does the repair.

## Network file systems
Use a queue on a local file system. On a network file system, such as NFS or SMB, use it from one host only:
memory-mapped files are not coherent across hosts, as each host has its own page cache, so a reader on another host
may see entries late, partly, or out of order, and writers of two hosts corrupt the queue. Opening a queue on a known
network file system warns of this. On Windows, a network drive reports the file system of the server, so that it is
not detected.

Each term stores the boot ID of the host whose first writer started it: on Linux the kernel's boot ID, shared by the
containers of a kernel, on macOS the boot session UUID, and on Windows a UUID made of the machine GUID and the boot
count. A writer that would join a writer alive refuses to open if the term was started on another host, or on this
host before it rebooted, and a reader warns of it: either a writer of another host is alive, which is not supported,
or the writer lock is stale. The boot ID is no liveness check, the writer lock still decides whether a writer is
alive; and the check is skipped if a boot ID is unknown.

### Stale locks
A process releases its locks when it ends, also when it crashes, but a host that crashes, or loses its connection,
may leave its locks on the file server until the server times them out: with NFSv4 when the client's lease expires,
about 90 seconds; with NFSv3 (the lock manager) only once the client reboots or the server clears its locks; with SMB
when the session times out, or later for durable handles. Until then, queue instances of other hosts fail to open,
after waiting for the open lock, or refuse to join a writer of another host, with a message naming the cause.

The gentlest ways out first:
1. Wait until the server times out the locks, for instance the NFSv4 lease.
2. Clear the locks of the crashed host on the server, for instance with `clear_locks` (NFSv3 on Linux) or by closing
   its open files (SMB).
3. Break the locks: `mmap-admin <dir> break-locks`, or `QueueAdmin.breakLocks()`.

**Only break the locks if no process on any host uses the queue any more.** The locks exclude writers from each other
and from admin changes, and a process holding a lock looks the same as a stale lock. Breaking the locks tries each
lock file of the queue, to list the locked ones, then deletes them all and creates the open, writer and reader lock
files anew, so that locks held on the deleted files no longer exclude anyone. It does not recover the queue: the next
writer to open recovers it as defined by its recovery mode, and releases the appender IDs of the crashed host. If
the server refuses to delete a lock file, for instance as it keeps it open for a durable handle, close it on the
server. Deleting all `<name>_*.lck` files of the queue by hand does the same, as long as no process uses the queue.

A stale writer lock held shared, without the boot ID check, would let the next writer join instead of recovering the
queue: its syncer would then move the durable index past the possibly torn entries of the crashed host, so that no
later recovery ever checks them.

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
* A copy never looks clean, as its file identity differs, and it is scanned from its first entry, so a copy inconsistent
  with its durable index is recovered too.
