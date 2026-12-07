# Queues
Package `org.tools4j.mmap.queue.api` contains the queue types, with `Queue.open(..)` as the main entry point.
Configuration is in `org.tools4j.mmap.queue.config`.

Main classes:
* `Queue`: a queue stored in a directory, opened as defined by an `OpenMode`; creates appenders, pollers and readers,
  and closes them when it is closed
* `Appender`: appends entries from a byte array or buffer, or zero-copy via `appending(..)` and `AppendingContext`;
  multiple appenders can append to the same queue concurrently
* `Poller`: sequential retrieval of entries via `EntryHandler` callback, which returns how to move to the next entry
  (see `Move`)
* `EntryReader`: random access to entries by index
* `EntryIterator`: iteration over entries from a start index, forward, backward or continuously (also returning
  entries appended later, like a continuous query)
* `IndexReader`: first and last index, and number of entries
* `QueueConfig`, `AppenderConfig`, `ReaderConfig` and `IndexReaderConfig`: configuration of the queue, appenders and
  readers; defaults can be set via system properties

## Concurrent Access
Appenders, pollers and readers are not thread-safe: each thread needs its own instances. Multiple appenders can
append to the same queue concurrently, and pollers and readers can read the queue while entries are being appended.

Closing a queue also closes the appenders, pollers and readers created through it that are still open, but it does not
stop the threads using them: closing one while another thread still uses it can crash the JVM, as its memory is
unmapped. Close the queue only once those threads have finished, with a happens-before edge such as `Thread.join()`
or a volatile flag they set when done; preferably each thread closes its own instances. Before closing any of them,
the queue warns through its error listener of each one still open that another thread created, so that the warning
precedes a crash if that thread still uses it (with a synchronous log appender).

## Entry length
An entry is stored in the payload file of its appender as an 8-byte header, the data length and a checksum of the data
(`EntryHeader`), followed by its data, at a position that is a multiple of 8, so that the data is 8-byte aligned.
Payload regions are mapped with an overlap beyond their end (see
[Region overlap](mappings.md#region-overlap)), so that an entry is accessible in one piece from the region it starts
in, also across a region end or the end of a payload file. Two entry lengths follow from the queue layout, available
through `Queue.layout()`:
* the **safe entry length**, equal to the payload overlap size, `QueueLayoutConfig.safeEntryLength()`: an entry up
  to this length fits at every position, and it is the capacity of `Appender.appending()`
* the **max entry length**, the payload region size plus the payload overlap size minus 8 bytes,
  `QueueLayoutConfig.maxEntryLength()`, for `Appender.appending(capacity)` and the `append(..)` methods: a longer entry
  that does not fit at the next position starts at the next payload region instead, leaving the rest of the current
  region unused

The payload overlap size is part of the queue layout, stored when the queue is created: 64 KB by default (system
property `mmap.queue.payloadOverlapSize`, or `QueueConfigurator.payloadOverlapSize(..)`), limited to the payload region
size unless set explicitly, and a positive multiple of 4096 up to the payload region size. Payload files are
physically larger than the max payload file size by the overlap size.

## Sync mode
Whether a queue syncs its entries to disk is part of the queue layout, stored when the queue is created, as all
writers of a queue must agree on it: `SyncMode` `ON`, `OFF` or `AUTO` (system property `mmap.queue.syncMode`, or
`QueueConfigurator.syncMode(..)`). The default `AUTO` is off for a queue in memory, on a file system of type `tmpfs`,
`ramfs` or `hugetlbfs`, for instance a queue in `/dev/shm` used to exchange data between processes, and on otherwise:
it is off only if the file system is known to be in memory, since syncing in memory only costs time, whereas not
syncing on disk loses entries on a crash of the operating system. `Queue.layout().syncMode()` returns the stored mode,
`ON` or `OFF`. Queues do not sync their entries yet; the mode is stored for the durability support to come.

## Checksums
With checksums, the appender stores a CRC-32C with each entry: of the data length and data, continued with the entry
index, which is not stored, so that it also detects an entry header pointing to the payload of another entry. Readers
don't verify entries themselves: `EntryHeader.storedChecksum()` returns the stored checksum, and
`EntryHeader.computeChecksum()` computes it from the entry as stored now; they differ if the entry is corrupt. Without
checksums, both return 0. An entry whose stored length is corrupt is read as an entry without data rather than
throwing, and fails the comparison. Computing the checksum reads the entry data once more when appending, using the
JVM's CRC intrinsics.

Whether entries have checksums is part of the queue layout, stored when the queue is created: `ChecksumMode` `ON`,
`OFF` or `AUTO` (system property `mmap.queue.checksums`, or `QueueConfigurator.checksumMode(..)`). The default `AUTO`
follows the [sync mode](#sync-mode): checksums are on if the queue syncs its entries to disk, and off otherwise, as
they detect almost nothing in memory. `Queue.layout().checksumMode()` returns the stored mode, `ON` or `OFF`.

`QueueAdmin` validates the checksums of an existing queue, or switches them on or off. It holds nothing between
operations; each operation takes the access it needs while it runs:
```java
QueueAdmin admin = QueueAdmin.of(new File("/tmp/myQueue"));
admin.enableChecksums();//or disableChecksums()
admin.validateChecksums(index -> System.out.println("invalid entry: " + index));
```
`validateChecksums(..)` reports each entry whose stored and computed checksums differ. It only reads the queue, also
while appenders are running: readers see complete entries only, as the appender writes length and checksum before
publishing the entry, so it validates the entries appended so far.

`enableChecksums()` and `disableChecksums()` change the queue with exclusive access: they lock the queue's meta file,
so that opening the queue waits until they are done, and claim all appender IDs, so that they fail if an appender is
open. An appender that crashed keeps its ID: `releaseAllAppenderIds()` or `releaseAppenderIds(ids)` release such IDs,
but only once the appenders holding them are known to be no longer running, as two appenders with the same ID
corrupt the queue. Appenders created afterwards use the new mode, also in queue instances opened before, but the layout and the readers
of those instances keep the previous one: close the instances of the queue first, or reopen them afterwards.
`enableChecksums()` computes and stores the checksum of every entry, syncs the payload files to disk and only then
sets the mode, so that an interrupted call leaves the queue without checksums and can be repeated.
`disableChecksums()` only changes the mode; the stored checksums are ignored from then on.

`copyTo(dir)` copies the queue to a new queue in another directory, with exclusive access, so that the copy is a
consistent snapshot; `copyTo(dir, false)` copies the entries appended so far, also while appenders are running. A copy
validates the checksums of the entries it copies and keeps their indices. `copyTo(..)` with a layout and a filter
creates the copy with another layout, for instance other region sizes or checksums switched on, and removes the
entries the filter rejects, for instance corrupt ones, which fail the copy otherwise; the entries after a removed
entry move down by one index per entry removed before them, so indices stored by applications must be adjusted:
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

`truncate(size)` removes the entries from the given size on, with exclusive access, for instance those of a crash
that were appended but not synced to disk; the other entries keep their indices. Their files are kept and used again
by the entries appended next; `deleteUnusedFiles()` deletes the files no entry refers to, with exclusive access: the
payload files of appender IDs without entries, and the rolled payload and header files after the last one an entry
refers to.

### Command line tool
The command line tool `mmap-admin` does the same from a shell, one command per `QueueAdmin` operation. Its
distribution, `mmap-queue-<version>-admin.zip`,
contains the start scripts `bin/mmap-admin` and `bin/mmap-admin.bat` and the jars of mmap-queue, mmap-mapping and
mmap-core; from source, `./gradlew :mmap-queue:installDist` installs it to `mmap-queue/build/install/mmap-admin`.
```
mmap-admin <queue-dir> info                 # the queue layout and the number of entries
mmap-admin <queue-dir> validate-checksums   # lists invalid entries, exit code 1 if there are any
mmap-admin <queue-dir> enable-checksums
mmap-admin <queue-dir> disable-checksums
mmap-admin <queue-dir> copy <dir> [--live]  # copies to a new queue, with --live while appenders are running
mmap-admin <queue-dir> compact               # rewrites the queue in place with one appender
mmap-admin <queue-dir> delete-entries <index>...  # removes entries, the later ones move down
mmap-admin <queue-dir> truncate <size>      # removes the entries from the given size on
mmap-admin <queue-dir> delete-unused-files  # deletes the files no entry refers to
mmap-admin <queue-dir> release-ids [<id>...]  # appender IDs left by crashed processes, all if none given
```
It runs on the class path of an application using mmap-queue too, with the JVM options of the library:
`java --add-exports=java.base/jdk.internal.misc=ALL-UNNAMED -cp <class path> org.tools4j.mmap.queue.tool.QueueAdminTool`.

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
